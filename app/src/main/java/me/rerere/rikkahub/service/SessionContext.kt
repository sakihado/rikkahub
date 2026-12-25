package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.context.ContextAction
import me.rerere.rikkahub.data.ai.context.ContextCommand
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.HandoffRange
import me.rerere.rikkahub.data.ai.context.ContextManager
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.ContextResponse
import me.rerere.rikkahub.data.ai.context.ContextStateException
import me.rerere.rikkahub.data.ai.context.ContextTrace
import me.rerere.rikkahub.data.ai.context.MaintenanceIntent
import me.rerere.rikkahub.data.ai.context.MaintenanceOrigin
import me.rerere.rikkahub.data.ai.context.PreparedModelRequest
import me.rerere.rikkahub.data.ai.context.RequestBudget
import me.rerere.rikkahub.data.ai.context.afterAnswerStep
import me.rerere.rikkahub.data.ai.context.applyCommand
import me.rerere.rikkahub.data.ai.context.editAgreement
import me.rerere.rikkahub.data.ai.context.elapsed
import me.rerere.rikkahub.data.ai.context.estimateText
import me.rerere.rikkahub.data.ai.context.manualTrim
import me.rerere.rikkahub.data.ai.context.observation
import me.rerere.rikkahub.data.ai.context.planMaintenance
import me.rerere.rikkahub.data.ai.context.requireConfirmed
import me.rerere.rikkahub.data.ai.context.summarySource
import me.rerere.rikkahub.data.ai.context.target
import me.rerere.rikkahub.data.ai.context.windowKey
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.partRef
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.RetainOnce
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.omitAttachments
import me.rerere.rikkahub.data.model.restoreAttachment
import me.rerere.rikkahub.data.model.updateMessageById
import me.rerere.rikkahub.data.model.withRecord
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid

/** Adapter between a single writer session and the transactional, session-independent planner. */
internal class SessionContext(
    private val session: ConversationSession,
    private val turn: ChatTurnContext,
    generateSummary: suspend (ChatTurnContext, List<UIMessage>, String, ContextTrace) -> String,
    private val compressing: String,
    private val onPrepared: (StepRequest, RequestBudget, ContextHistory) -> Unit = { _, _, _ -> },
    private val trace: ContextTrace = { _, _ -> },
) {
    private var pending = emptySet<RetainOnce>()
    private var previousSteps = 0
    private var preparedBudget: RequestBudget? = null
    private var compactionReceipt: String? = null
    private var stageObserver: (String) -> Unit = {}

    private fun validate(history: ContextHistory) {
        history.requireCurrent(session.committed.value, fullBranch = false)
        check(turn.bindingIsCurrent()) { "Conversation environment changed" }
    }

    private val manager = ContextManager(turn.providerSetting, trace, turn.model, validate = ::validate) { source, instructions ->
        stageObserver("summarizing")
        session.processingStatus.value = compressing
        try {
            generateSummary(
                turn, source.render(), buildCompressPrompt(instructions), trace,
            )
        } finally {
            session.processingStatus.value = null
        }
    }

    suspend fun prepare(
        messages: List<UIMessage>,
        rejected: StepRequest?,
        project: suspend (ContextProjection) -> PreparedModelRequest,
    ): StepRequest {
        var history = ContextHistory(messages, session.committed.value.contextState)
        if (rejected != null && !history.state.policy.enabled) return rejected
        // This is the first point after the *whole* batch, including any later siblings and notices.
        // An input-rejection retry repeats the receipt, never the agent request.
        val agent = if (rejected == null) turn.scope.compaction.take(history) else null
        suspend fun prepareCurrent() = manager.prepare(history, { trace("fallback", 1) }, session.inputObservation,
            rejected = rejected != null, agent = agent, retryReceipt = compactionReceipt.takeIf { rejected != null }, project = project)
        val prepared = try {
            try {
                prepareCurrent()
            } catch (stale: ContextStateException) {
                // Only the pre-execution validation can request a policy refresh. Never retry a billed summary
                // or redirect an active agent to another branch.
                val latest = session.committed.value
                if (stale.errorCode != "STALE_MAINTENANCE" || !history.matches(latest) ||
                    history.state.policy == latest.contextState.policy) throw stale
                currentCoroutineContext().ensureActive()
                history = ContextHistory(messages, latest.contextState)
                prepareCurrent()
            }
        } catch (e: Exception) {
            trace(if (e is CancellationException) "cancelled" else "blocked", 1)
            throw e
        }
        currentCoroutineContext().ensureActive()
        // Summary generation and candidate measurement can suspend. Do not commit a stale target.
        validate(history)
        // A dynamic tail or new local estimate alone is not a recovery. Returning the rejected
        // request makes the loop surface the original provider error without another dispatch.
        if (rejected != null && (prepared.state == history.state || prepared.request.messages == rejected.messages ||
            prepared.budget.localTokens >= checkNotNull(preparedBudget).localTokens)) return rejected
        val result = prepared.record?.let { record ->
            prepared.state.withRecord(record)
        } ?: prepared.state
        if (result != history.state) {
            val start = System.nanoTime()
            session.commitContext(history, result, reason = ConversationWriteReason.CHECKPOINT)
            trace("commit_ms", elapsed(start).toInt())
        }
        val live = ContextHistory(messages, result)
        pending = live.liveRetain.filterTo(mutableSetOf()) { once ->
            live.units(once.source.messageId).any { it.temporary &&
                (if (once.source.index == -1) it.part is me.rerere.ai.ui.UIMessagePart.Text else it.index == once.source.index) }
        }
        previousSteps = messages.lastOrNull()?.takeIf { it.role == me.rerere.ai.core.MessageRole.ASSISTANT }?.stepCount ?: 0
        preparedBudget = prepared.budget
        compactionReceipt = if (agent != null) prepared.record?.result ?: "disabled" else null
        onPrepared(prepared.request, prepared.budget, live)
        return prepared.request.copy(windowKey = live.windowKey(turn.inputSource), estimatedInput = prepared.budget.inputTokens)
    }

    /** Tool results are individual commits. Only provider steps consume a prepared budget or bind NEXT. */
    suspend fun onDurableStep(message: UIMessage) {
        val compaction = turn.scope.compaction
        if (compaction.awaitingResult) compaction.committed(message, session.replyHistory(message.id))
        val stateTool = turn.scope.sessionState
        if (stateTool.awaitingResult) {
            val history = session.replyHistory(message.id)
            val change = stateTool.committed(message, history) ?: error("Session change lost its execution scope")
            session.commitContext(history, history.state.copy(work = history.state.work + change),
                reason = ConversationWriteReason.CHECKPOINT)
        }
        if ((message.stepCount ?: 0) <= previousSteps || preparedBudget == null) return
        previousSteps = message.stepCount ?: 0
        session.inputObservation = preparedBudget?.observation(message.lastUsage)
        preparedBudget = null
        message.lastUsage?.reportedInput?.let { trace("provider_input", it) }
        if (pending.isEmpty()) return
        val history = session.replyHistory(message.id)
        val next = history.afterAnswerStep(pending)
        if (next != history.state) session.commitContext(history, next, reason = ConversationWriteReason.CHECKPOINT)
        pending = emptySet()
    }

    // Regeneration commits in the middle of a conversation. The suffix isn't part of this answer.
    private fun ConversationSession.replyHistory(id: Uuid): ContextHistory {
        val chat = committed.value
        val index = chat.currentMessages.indexOfFirst { it.id == id }
        check(index >= 0 && replyMessageId.value == id)
        return ContextHistory(chat.currentMessages.take(index + 1), chat.contextState)
    }

    suspend fun compact(keep: Int, instructions: String, onStage: (String) -> Unit = {}) {
        stageObserver = onStage
        try {
            onStage("planning")
            val history = ContextHistory(session.committed.value)
            val result = manager.compact(history, keep, instructions)
            onStage("persisting")
            session.commitContext(history, result.state, clearSuggestions = true)
        } finally {
            stageObserver = {}
        }
    }
}

private fun maintenanceOrigin(requestId: String?) =
    if (requestId == null) MaintenanceOrigin.USER else MaintenanceOrigin.DEBUG

internal suspend fun runTrackedCompaction(
    session: ConversationSession,
    provider: me.rerere.ai.provider.ProviderSetting?,
    keep: Int,
    instructions: String,
    diagnostics: ChatDiagnostics,
    debugRequestId: String? = null,
    onRefresh: (ConversationSession, String?) -> Unit = { _, _ -> },
    model: Model = Model(),
    version: String? = null,
    range: HandoffRange? = null,
    validateTarget: () -> Unit = {},
    summarize: suspend (ContextProjection, String, ContextTrace) -> String,
) {
    var currentStage = "planning"
    fun reportStage(stage: String) {
        currentStage = stage
        diagnostics.progress(debugRequestId, stage)
        diagnostics.record(session.id, "compress", stage, requestId = debugRequestId)
        onRefresh(session, "compressing")
    }
    val trace: ContextTrace = { kind, count ->
        diagnostics.record(session.id, "compress", kind, requestId = debugRequestId, count = count)
    }
    try {
        reportStage("planning")
        val history = ContextHistory(session.committed.value)
        val manager = ContextManager(provider, trace, model, validate = { source ->
            source.requireConfirmed(version, model, provider)
            source.requireCurrent(session.committed.value, fullBranch = true)
            validateTarget()
        }) { projection, prompt ->
            reportStage("summarizing")
            summarize(projection, prompt, trace)
        }
        val compacted = manager.compact(history, keep, instructions, maintenanceOrigin(debugRequestId), range)
        reportStage("persisting")
        validateTarget()
        session.commitContext(history, compacted.state, clearSuggestions = true)
        diagnostics.record(session.id, "compress", "completed", requestId = debugRequestId)
        diagnostics.progress(debugRequestId, "completed", DebugExecution.COMPLETED, persisted = true)
        onRefresh(session, null)
    } catch (e: CancellationException) {
        diagnostics.record(session.id, "compress", "cancelled", requestId = debugRequestId)
        diagnostics.progress(debugRequestId, currentStage, DebugExecution.CANCELLED, persisted = false)
        onRefresh(session, null)
        throw e
    } catch (e: Exception) {
        diagnostics.record(session.id, "compress", "failed", requestId = debugRequestId, error = e)
        diagnostics.progress(debugRequestId, currentStage, DebugExecution.FAILED, persisted = false, error = e)
        onRefresh(session, null)
        throw e
    }
}

internal suspend fun ConversationSession.commitContext(
    source: ContextHistory,
    result: ConversationContext,
    clearSuggestions: Boolean = false,
    requireIdle: Boolean = false,
    reason: ConversationWriteReason = ConversationWriteReason.USER_EDIT,
) {
    currentCoroutineContext().ensureActive()
    val updated = update { latest ->
        if (requireIdle) check(getJob() == null && source.original.size == latest.messageNodes.size) { "会话正在生成或已变化" }
        source.requireCurrent(latest, fullBranch = requireIdle || clearSuggestions)
        latest.copy(
            contextState = result.copy(policy = latest.contextState.policy),
            chatSuggestions = if (clearSuggestions) emptyList() else latest.chatSuggestions,
        )
    }
    try {
        flush(reason)
    } catch (error: Exception) {
        tryUpdate { latest ->
            if (latest.contextState != updated.contextState) null else latest.copy(contextState = source.state)
        }
        throw error
    }
}

/**
 * Conversation-scoped context maintenance operations (manual/debug compaction, attachment omission
 * and restoration, tool history trimming, checkpoint revision, and policy updates).
 */
internal class ConversationContextController(
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val requestFactory: ChatRequestFactory,
    private val diagnostics: ChatDiagnostics,
    private val launchCompressingJob: (Uuid, suspend () -> Unit) -> Job,
    private val onRefreshDiagnostics: (ConversationSession, String?) -> Unit,
    private val onCompressionError: (Uuid, Throwable) -> Unit,
) {
    suspend fun compressConversation(
        session: ConversationSession,
        additionalPrompt: String,
        keepRecentMessages: Int = 0,
        debugRequestId: String? = null,
        version: String? = null,
        range: HandoffRange? = null,
    ) {
        synchronized(session) {
            check(session.getJob() == null) { context.getString(R.string.chat_page_compress_blocked_generating) }
            launchCompressionJob(
                session = session,
                additionalPrompt = additionalPrompt,
                keepRecentMessages = keepRecentMessages,
                debugRequestId = debugRequestId,
                version = version,
                range = range,
            ) { result ->
                result.onFailure { error ->
                    onCompressionError(session.id, error)
                }
            }
        }
    }

    suspend fun compactAttachments(
        session: ConversationSession,
        keepRecentMessages: Int,
        version: String?,
        debugRequestId: String?,
    ) {
        check(!session.isGenerating) { context.getString(R.string.chat_compact_attachments_blocked_generating) }
        val settings = settingsStore.awaitLoaded()
        val conversation = session.committed.value
        val history = ContextHistory(conversation)
        val model = settings.getChatModelOf(conversation)
        val provider = model?.findProvider(settings.providers)
        history.requireConfirmed(version, model, provider)
        val plan = history.planMaintenance(maintenanceOrigin(debugRequestId), MaintenanceIntent.TRIM_ONLY,
            provider, keepRecentMessages, model = model ?: Model(), attachmentsOnly = true)
        val targets = plan.attachments.groupBy { it.messageId }
        check(targets.isNotEmpty()) { context.getString(R.string.chat_compact_attachments_nothing) }
        currentCoroutineContext().ensureActive()
        session.update { latest ->
            check(session.getJob() == null) { context.getString(R.string.chat_compact_attachments_blocked_generating) }
            history.requireCurrent(latest, fullBranch = true)
            latest.updateCurrentMessages(latest.currentMessages.map { message ->
                targets[message.id]?.let { message.omitAttachments(it) } ?: message
            })
        }
        session.flush()
    }

    suspend fun restoreAttachment(session: ConversationSession, messageId: Uuid, partIndex: Int) {
        session.update { latest ->
            latest.updateMessageById(messageId) { message ->
                message.copy(
                    parts = message.parts.mapIndexed { index, part ->
                        if (index == partIndex) part.restoreAttachment() else part
                    }
                )
            }
        }
        session.flush()
    }

    suspend fun trimHistory(
        session: ConversationSession,
        keepRecentMessages: Int = 4,
        version: String? = null,
        debugRequestId: String? = null,
    ) {
        check(!session.isGenerating) {
            context.getString(R.string.chat_trim_history_blocked_generating)
        }
        val settings = settingsStore.awaitLoaded()
        val conversation = session.committed.value
        val model = settings.getChatModelOf(conversation)
        val provider = model?.findProvider(settings.providers)
        val history = ContextHistory(conversation)
        val result = history.manualTrim(provider, keepRecentMessages, maintenanceOrigin(debugRequestId))
        history.requireConfirmed(version, model, provider)
        check(result !== history) { context.getString(R.string.chat_trim_history_nothing) }
        session.commitContext(history, result.state, requireIdle = true)
    }

    suspend fun manageContext(session: ConversationSession, command: ContextCommand): ContextResponse =
        withContext(Dispatchers.Default) {
            val conversation = session.committed.value
            val history = ContextHistory(conversation)
            val message = history.target(command)
            if (command.action == ContextAction.READ) {
                require(command.index >= 0)
                val reader = ConversationHistoryReader(ToolOutputStore(context), session.id) { history.branch }
                val page = reader.read(partRef(message.id, command.index), command.offset)
                return@withContext ContextResponse(
                    page.content,
                    nextOffset = if (page.hasMore) page.offset + page.content.length else null,
                )
            }
            check(session.getJob() == null) { "生成中，请稍后再操作" }
            val settings = settingsStore.awaitLoaded()
            if (command.action == ContextAction.PREVIEW) {
                val (messages, prompt) = history.summarySource(command)
                val turn = requestFactory.createContext(settings, conversation, forCompression = true,
                    live = { settingsStore.settingsFlow.value to session.committed.value })
                val text = requestFactory.generateCompressionSummary(turn, messages, prompt)
                check(history.matches(session.committed.value)) { "预览期间会话已变化" }
                return@withContext ContextResponse(text, estimateText(text).toInt())
            }
            val provider = settings.getChatModelOf(conversation)?.findProvider(settings.providers)
            val next = history.applyCommand(command, provider)
            session.commitContext(history, next.state, requireIdle = true)
            ContextResponse()
        }

    suspend fun editAgreement(session: ConversationSession, action: ConversationAction.Agreement) {
        val history = ContextHistory(session.committed.value)
        val next = history.editAgreement(action.text, action.locked, action.version)
        session.commitContext(history, next, requireIdle = true)
        session.retainDraft()
    }

    suspend fun updateContextPolicy(session: ConversationSession, action: ConversationAction.Policy) {
        session.update {
            val policy = if (action.preserveStrict) action.policy.copy(strictInputTokens = it.contextState.policy.strictInputTokens)
                else action.policy
            it.copy(contextState = it.contextState.copy(policy = policy))
        }
        session.retainDraft()
        session.flush()
    }

    suspend fun reviseCheckpoint(session: ConversationSession, id: Uuid, text: String?, version: String) {
        val history = ContextHistory(session.committed.value)
        require(history.branchVersion == version && history.checkpoints.any { it.id == id }) { "交接版本已失效" }
        session.commitContext(history, history.state.revise(id, text), requireIdle = true)
    }

    private fun launchCompressionJob(
        session: ConversationSession,
        additionalPrompt: String,
        keepRecentMessages: Int,
        debugRequestId: String? = null,
        version: String?,
        range: HandoffRange?,
        onResult: (Result<Unit>) -> Unit,
    ): Job {
        val delivered = AtomicBoolean(false)
        val approved = session.committed.value
        var startedBody = false
        val deliver = { result: Result<Unit> -> if (delivered.compareAndSet(false, true)) onResult(result) }
        val job = launchCompressingJob(session.id) {
            startedBody = true
            session.processingStatus.value = context.getString(R.string.chat_page_compressing)
            try {
                val turn = requestFactory.createContext(settingsStore.awaitLoaded(), approved, forCompression = true,
                    live = { settingsStore.settingsFlow.value to session.committed.value })
                runTrackedCompaction(
                    session = session,
                    provider = turn.providerSetting,
                    model = turn.model,
                    keep = keepRecentMessages,
                    instructions = additionalPrompt,
                    diagnostics = diagnostics,
                    debugRequestId = debugRequestId,
                    onRefresh = onRefreshDiagnostics,
                    version = version,
                    range = range,
                    validateTarget = { check(turn.bindingIsCurrent()) { "会话或维护模型已变化，请重新确认" } },
                ) { source, instructions, trace ->
                    requestFactory.generateCompressionSummary(
                        turn,
                        source.render(),
                        buildCompressPrompt(instructions),
                        trace,
                    )
                }
                deliver(Result.success(Unit))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                deliver(Result.failure(e))
            } finally {
                session.processingStatus.value = null
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                if (!startedBody) {
                    val outcome = if (cause is CancellationException) DebugExecution.CANCELLED else DebugExecution.FAILED
                    diagnostics.progress(debugRequestId, "planning", outcome, persisted = false, error = cause)
                }
                deliver(Result.failure(cause))
            }
        }
        session.setJob(job, activity = SessionActivity.Compressing)
        return job
    }
}
