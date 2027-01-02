package me.rerere.rikkahub.service

import android.app.Application
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.DataAccess
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.TurnInputs
import me.rerere.rikkahub.data.ai.compressionContext
import me.rerere.rikkahub.data.ai.compressionInputs
import me.rerere.rikkahub.data.ai.context.ContextAction
import me.rerere.rikkahub.data.ai.context.ContextCommand
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextManager
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.ContextResearch
import me.rerere.rikkahub.data.ai.context.ContextResponse
import me.rerere.rikkahub.data.ai.context.ContextStateException
import me.rerere.rikkahub.data.ai.context.ContextTrace
import me.rerere.rikkahub.data.ai.context.HandoffRange
import me.rerere.rikkahub.data.ai.context.InformationPolicy
import me.rerere.rikkahub.data.ai.context.InputPreference
import me.rerere.rikkahub.data.ai.context.MainInputWindow
import me.rerere.rikkahub.data.ai.context.MaintenanceIntent
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import me.rerere.rikkahub.data.ai.context.MaintenanceOrigin
import me.rerere.rikkahub.data.ai.context.MaintenancePlan
import me.rerere.rikkahub.data.ai.context.MaintenancePreview
import me.rerere.rikkahub.data.ai.context.ManualFeedback
import me.rerere.rikkahub.data.ai.context.RequestMeter
import me.rerere.rikkahub.data.ai.context.ResearchEvent
import me.rerere.rikkahub.data.ai.context.ResearchLink
import me.rerere.rikkahub.data.ai.context.ResearchStage
import me.rerere.rikkahub.data.ai.context.SampleScope
import me.rerere.rikkahub.data.ai.context.applyCommand
import me.rerere.rikkahub.data.ai.context.committed
import me.rerere.rikkahub.data.ai.context.editAgreement
import me.rerere.rikkahub.data.ai.context.estimateText
import me.rerere.rikkahub.data.ai.context.fingerprint
import me.rerere.rikkahub.data.ai.context.locate
import me.rerere.rikkahub.data.ai.context.maintenanceTarget
import me.rerere.rikkahub.data.ai.context.planMaintenance
import me.rerere.rikkahub.data.ai.context.preview
import me.rerere.rikkahub.data.ai.context.requireApproval
import me.rerere.rikkahub.data.ai.context.requireConfirmed
import me.rerere.rikkahub.data.ai.context.resolve
import me.rerere.rikkahub.data.ai.context.summarySource
import me.rerere.rikkahub.data.ai.context.target
import me.rerere.rikkahub.data.ai.dataAccess
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.partRef
import me.rerere.rikkahub.data.ai.liveTurn
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.ai.replayParams
import me.rerere.rikkahub.data.ai.routeKey
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ModelStep
import me.rerere.rikkahub.data.model.selectedCandidate

/** Adapt only the confirmed view, measurements and checkpoint writer, never inbox or job ownership. */
internal fun ConversationSession.contextPort() = ContextPort(
    chat = { committed.value }, reply = { replyMessageId.value }, step = { liveSupplementStep.value },
    mainInputs = mainInputs, observed = { inputObservation }, observe = { inputObservation = it },
    status = { processingStatus.value = it },
    reserve = { history, source, validate -> reserveHandoff(history, source) { validate() } },
    checkpoint = { history, result, acknowledged, validate ->
        commitContext(history, result, reason = ConversationWriteReason.CHECKPOINT, onAcknowledged = acknowledged) { validate() }
    },
)

/** Persist only the attempted source, never the candidate's trims, omissions or summary.
 * Acknowledgement advances the binding even if generation or the final commit later fails. */
private suspend fun ConversationSession.reserveHandoff(
    history: ContextHistory,
    source: String,
    validateTarget: (ConversationContext?) -> Unit,
): ContextHistory {
    val reserved = history.state.copy(lastUnproductiveSource = source)
    var confirmed: ConversationContext? = null
    commitContext(history, reserved, reason = ConversationWriteReason.CHECKPOINT, onAcknowledged = {
        confirmed = reserved
    }) { validateTarget(confirmed) }
    return history.copy(state = reserved)
}

private fun maintenanceOrigin(requestId: String?) =
    if (requestId == null) MaintenanceOrigin.USER else MaintenanceOrigin.DEBUG

internal fun ContextHistory.sampleScope(route: String) = with(state) {
    SampleScope(route, nodeIds, excludedMessages,
        policy.triggerTokens.takeIf { it > 0 }?.let { InputPreference(it, policy.targetPercent) })
}

// Anchor idle observations to a real selected response for the existing visibility filter.
// No fabricated execution, duplicate transcript, or fallback across branches.
private fun Conversation.manualResearch(journal: ContextJournal?): ContextResearch? {
    if (journal == null || !journal.enabled.value) return null
    val excluded = contextState.excludedMessages
    for (node in messageNodes.asReversed()) {
        val answer = node.selectedCandidate ?: continue
        if (answer.id in excluded || answer.questionId in excluded || answer.originals.any { it.id in excluded }) continue
        val step = answer.originals.lastOrNull { it is ModelStep } as? ModelStep ?: continue
        return journal.open(ResearchLink(id, answer.id, step.executionId, step.id, Uuid.random()))
    }
    return null
}

/** Snapshot already authorized by the caller; do not reopen a possibly different session. */
internal suspend fun Conversation.previewMaintenance(
    resources: me.rerere.rikkahub.data.ai.LocalResources,
    options: MaintenanceOptions,
    origin: MaintenanceOrigin,
    meter: RequestMeter,
    journal: ContextJournal?,
    samples: MainInputWindow?,
    offset: Int = 0,
    limit: Int = Int.MAX_VALUE,
    information: InformationPolicy = InformationPolicy.AGENT,
) = manualPlan(resources.target, options, origin, offset, limit, resources.access, meter,
    information, journal, samples = samples).second

/** The read-only debug view and the two clients use the same snapshot and the same projection. */
internal suspend fun Conversation.manualPlan(
    target: LocalExecutionTarget?,
    options: MaintenanceOptions,
    origin: MaintenanceOrigin,
    offset: Int = 0,
    limit: Int = Int.MAX_VALUE,
    access: DataAccess = DataAccess(),
    meter: RequestMeter = AppRequestMeter,
    information: InformationPolicy = InformationPolicy.AGENT,
    journal: ContextJournal? = null,
    execute: Boolean = false,
    samples: MainInputWindow? = null,
): Pair<MaintenancePlan, MaintenancePreview> {
    val model = target?.model ?: Model()
    val history = ContextHistory(this, access)
    val research = manualResearch(journal)
    research?.record {
        ResearchEvent.Manual(!execute, origin == MaintenanceOrigin.DEBUG, options.intent, options.scope,
            options.goal, options.moveCompleted, options.includeActivated, options.includeRecent,
            options.onlyTools, options.includeAttachments, options.protect.size)
    }
    val plan = history.planMaintenance(origin, options.intent, target?.setting, instructions = options.focus,
        model = model, options = options, params = target.replayParams(this) ?: TextGenerationParams(model),
        meter = meter, information = information, research = research)
    val comparable = target?.let {
        samples?.outlook(history.sampleScope(it.routeKey()), null, System.currentTimeMillis())
    }
    val feedback = comparable?.feedback?.run { ManualFeedback(preference.tokens, preference.percent, steps, measured, hits) }
    val preview = plan.preview(target?.model, target?.requestKey, offset, limit)
    // Bind even when the changed grant happened not to affect the current selection.
    val grant = fingerprint("${access.memorySource}:${access.historyScope}:${access.legacyMemoryScopes.sorted()}")
    val readBack = target?.capabilities?.supportsFunctions == true
    return plan to preview.copy(version = fingerprint("$maintenanceTarget:$grant:$readBack:${preview.version}"),
        readBack = readBack, feedback = feedback, lastDeferred = comparable?.prior?.lastOrNull()?.change?.deferred)
}

internal suspend fun ConversationSession.handoffBinding(turn: ChatTurnContext): (ConversationContext?) -> Unit {
    val owner = currentCoroutineContext().job
    return { confirmed ->
        check(getJob() === owner) { "上下文维护任务已变化" }
        check(turn.bindingIsCurrent(confirmed)) { "会话或维护模型已变化，请重新确认" }
    }
}

internal suspend fun runTrackedCompaction(
    session: ConversationSession,
    target: LocalExecutionTarget,
    keep: Int,
    instructions: String,
    diagnostics: ChatDiagnostics,
    debugRequestId: String? = null,
    onRefresh: (ConversationSession, String?) -> Unit = { _, _ -> },
    version: String? = null,
    range: HandoffRange? = null,
    validateTarget: (confirmed: ConversationContext?) -> Unit = {},
    params: TextGenerationParams = TextGenerationParams(target.model, customHeaders = target.model.customHeaders),
    approved: MaintenancePlan? = null,
    access: DataAccess = DataAccess(),
    start: Long = System.nanoTime(),
    meter: RequestMeter = AppRequestMeter,
    summarize: suspend (ContextProjection, String, ContextTrace, ConversationContext) -> String,
) {
    var currentStage = "planning"
    var persisted = false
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
        val history = approved?.window?.history ?: ContextHistory(session.committed.value, access)
        val plan = approved ?: history.planMaintenance(maintenanceOrigin(debugRequestId), MaintenanceIntent.HANDOFF,
            target.setting, keep, instructions, target.model, range = range, params = params, meter = meter)
        history.requireConfirmed(version, target.model, target.requestKey)
        history.requireCurrent(session.committed.value, fullBranch = true)
        validateTarget(null)
        val reserved = plan.selection.handoff?.let {
            session.reserveHandoff(history, checkNotNull(it.source), validateTarget)
        } ?: history
        val manager = ContextManager(target.setting, trace, target.model, manualParams = params, meter = meter, validate = {
            reserved.requireCurrent(session.committed.value, fullBranch = true)
            validateTarget(reserved.state)
        }) { projection, prompt ->
            reportStage("summarizing")
            summarize(projection, prompt, trace, reserved.state)
        }
        val compacted = manager.applyManual(plan, start)
        reportStage("persisting")
        session.commitContext(reserved, compacted.state, clearSuggestions = true, onAcknowledged = {
            persisted = true
            approved?.research?.result(ResearchStage.COMMITTED)
        }) {
            validateTarget(if (persisted) compacted.state else reserved.state)
        }
        diagnostics.record(session.id, "compress", "completed", requestId = debugRequestId)
        diagnostics.progress(debugRequestId, "completed", DebugExecution.COMPLETED, persisted = true)
        onRefresh(session, null)
    } catch (e: CancellationException) {
        if (!persisted) approved?.research?.result(ResearchStage.CANCELLED)
        diagnostics.record(session.id, "compress", "cancelled", requestId = debugRequestId)
        diagnostics.progress(debugRequestId, currentStage, DebugExecution.CANCELLED, persisted = persisted)
        onRefresh(session, null)
        throw e
    } catch (e: Exception) {
        if (!persisted) approved?.research?.result(ResearchStage.FAILED)
        diagnostics.record(session.id, "compress", "failed", requestId = debugRequestId, error = e)
        diagnostics.progress(debugRequestId, currentStage, DebugExecution.FAILED, persisted = persisted, error = e)
        onRefresh(session, null)
        throw e
    }
}

internal suspend fun ConversationSession.applyLocalMaintenance(
    plan: MaintenancePlan,
    start: Long,
    meter: RequestMeter,
    validate: (Conversation) -> Unit,
) {
    require(!plan.requiresModel)
    var persisted = false
    try {
        val next = ContextManager(null, meter = meter) { _, _ -> error("Local maintenance cannot call a model") }
            .applyManual(plan, start)
        commitContext(plan.window.history, next.state, requireIdle = true, onAcknowledged = {
            persisted = true
            plan.research?.result(ResearchStage.COMMITTED)
        }) { validate(it) }
    } catch (e: Exception) {
        if (!persisted) plan.research?.result(if (e is CancellationException) ResearchStage.CANCELLED else ResearchStage.FAILED)
        throw e
    }
}

internal suspend fun ConversationSession.commitContext(
    source: ContextHistory,
    result: ConversationContext,
    clearSuggestions: Boolean = false,
    requireIdle: Boolean = false,
    reason: ConversationWriteReason = ConversationWriteReason.USER_EDIT,
    retainDraft: Boolean = false,
    onAcknowledged: () -> Unit = {},
    validateTarget: (Conversation) -> Unit = {},
) {
    writeContext(reason, retainDraft, onAcknowledged) { latest ->
        if (requireIdle) check(getJob() == null && source.nodeIds.size == latest.messageNodes.size) { "会话正在生成或已变化" }
        source.requireCurrent(latest, fullBranch = requireIdle || clearSuggestions)
        validateTarget(latest)
        latest.copy(
            contextState = result.copy(policy = latest.contextState.policy),
            chatSuggestions = if (clearSuggestions) emptyList() else latest.chatSuggestions,
        )
    }
    // A late switch stops continuation, not the already acknowledged edit.
    val confirmed = committed.value
    source.copy(state = result).requireCurrent(confirmed, fullBranch = requireIdle || clearSuggestions)
    validateTarget(confirmed)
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
    private val meter: RequestMeter get() = requestFactory.requestMeter

    private fun requireBinding(latest: Conversation, target: LocalExecutionTarget?, access: DataAccess) {
        val settings = settingsStore.settingsFlow.value
        check(settings.localTarget(latest)?.requestKey == target?.requestKey && settings.dataAccess(latest) == access) {
            "维护目标或访问权限已变化，请重新确认"
        }
    }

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

    suspend fun preview(session: ConversationSession, options: MaintenanceOptions): MaintenancePreview =
        withContext(Dispatchers.Default) {
            val chat = session.committed.value
            val settings = settingsStore.awaitLoaded()
            chat.previewMaintenance(settings.compressionInputs(chat).resources, options, MaintenanceOrigin.USER,
                meter, diagnostics.contextJournal, session.mainInputs)
        }

    suspend fun maintain(
        session: ConversationSession,
        action: ConversationAction.Maintain,
        debugRequestId: String?,
    ): MaintenancePreview = withContext(Dispatchers.Default) {
        val start = System.nanoTime()
        check(session.getJob() == null) { context.getString(R.string.chat_page_compress_blocked_generating) }
        val settings = settingsStore.awaitLoaded()
        val chat = session.committed.value
        val inputs = settings.compressionInputs(chat)
        val (plan, preview) = chat.manualPlan(inputs.resources.target, action.options, maintenanceOrigin(debugRequestId),
            access = inputs.resources.access, meter = meter, journal = diagnostics.contextJournal, execute = true,
            samples = session.mainInputs)
        try {
            preview.requireApproval(action.options, action.version, action.confirmModel)
        } catch (e: ContextStateException) {
            plan.research?.result(if (e.errorCode == "STALE_MAINTENANCE") ResearchStage.STALE else ResearchStage.BLOCKED)
            throw e
        }
        currentCoroutineContext().ensureActive()
        val history = plan.window.history
        if (!preview.canApply) {
            plan.research?.result(ResearchStage.BLOCKED)
            return@withContext preview
        }
        if (plan.requiresModel) {
            synchronized(session) {
                check(session.getJob() == null)
                requireBinding(session.committed.value, inputs.resources.target, inputs.resources.access)
                history.requireCurrent(session.committed.value, fullBranch = true)
                launchCompressionJob(
                    session = session,
                    debugRequestId = debugRequestId,
                    plan = plan,
                    start = start,
                    inputs = inputs,
                ) {
                    it.onFailure { error -> onCompressionError(session.id, error) }
                }
            }
        } else {
            session.applyLocalMaintenance(plan, start, meter) {
                requireBinding(it, inputs.resources.target, inputs.resources.access)
            }
        }
        preview
    }

    suspend fun trimHistory(
        session: ConversationSession,
        keepRecentMessages: Int,
        version: String?,
        debugRequestId: String?,
        attachmentsOnly: Boolean = false,
    ) = withContext(Dispatchers.Default) {
        val start = System.nanoTime()
        check(!session.isGenerating) { context.getString(R.string.chat_trim_history_blocked_generating) }
        val settings = settingsStore.awaitLoaded()
        val conversation = session.committed.value
        val history = ContextHistory(conversation, settings.dataAccess(conversation))
        val target = settings.localTarget(conversation)
        history.requireConfirmed(version, target?.model, target?.requestKey)
        val model = target?.model ?: Model()
        val plan = history.planMaintenance(maintenanceOrigin(debugRequestId), MaintenanceIntent.TRIM_ONLY,
            target?.setting, keepRecentMessages, model = model, attachmentsOnly = attachmentsOnly,
            params = target.replayParams(conversation) ?: TextGenerationParams(model), meter = meter)
        check(plan.candidate !== history) {
            context.getString(if (attachmentsOnly) R.string.chat_compact_attachments_nothing else R.string.chat_trim_history_nothing)
        }
        val next = ContextManager(target?.setting, meter = meter) { _, _ -> error("Trim cannot call a model") }.applyManual(plan, start)
        session.commitContext(history, next.state, requireIdle = true) {
            requireBinding(it, target, settings.dataAccess(conversation))
        }
    }

    suspend fun restoreAttachment(session: ConversationSession, messageId: Uuid, partIndex: Int, version: String? = null) {
        session.writeContext { latest ->
            val history = ContextHistory(latest)
            require(version != null && history.statusFor(messageId)?.version == version)
            val (id, slot) = history.locate(messageId, partIndex)
            val state = latest.contextState
            latest.copy(contextState = state.copy(omitted = state.omitted.filterNotTo(mutableSetOf()) {
                it.source.messageId == id && it.source.index == slot
            }))
        }
    }

    suspend fun manageContext(session: ConversationSession, command: ContextCommand): ContextResponse =
        withContext(Dispatchers.Default) {
            val conversation = session.committed.value
            val history = ContextHistory(conversation)
            if (command.action == ContextAction.READ) {
                val resolved = history.resolve(command)
                require(command.index >= 0)
                val reader = ConversationHistoryReader(ToolOutputStore(context), session.id) { history.branch }
                val page = reader.read(partRef(resolved.messageId, resolved.index), command.offset)
                return@withContext ContextResponse(
                    page.content,
                    nextOffset = if (page.hasMore) page.offset + page.content.length else null,
                )
            }
            check(session.getJob() == null) { "生成中，请稍后再操作" }
            val settings = settingsStore.awaitLoaded()
            history.requireCurrent(session.committed.value, fullBranch = true)
            if (command.action == ContextAction.PREVIEW) {
                val (messages, prompt) = history.summarySource(command)
                val turn = settings.compressionInputs(conversation).compressionContext(
                    conversation,
                    live = { settingsStore.settingsFlow.value.liveTurn(session.committed.value, checkNotNull(conversation.config), compression = true) },
                    meter = meter,
                )
                check(turn.bindingIsCurrent() && session.getJob() == null) { "预览目标已变化" }
                val text = requestFactory.generateCompressionSummary(turn, messages, prompt)
                check(turn.bindingIsCurrent() && history.matches(session.committed.value)) { "预览期间会话已变化" }
                return@withContext ContextResponse(text, estimateText(text).toInt())
            }
            val target = settings.localTarget(conversation)
            val access = settings.dataAccess(conversation)
            val next = history.applyCommand(command, target?.setting, target.replayParams(conversation), meter, trimAccess = access)
            session.commitContext(history, next.state, requireIdle = true) {
                requireBinding(it, target, access)
            }
            ContextResponse()
        }

    suspend fun editAgreement(session: ConversationSession, action: ConversationAction.Agreement) {
        val history = ContextHistory(session.committed.value)
        val next = history.editAgreement(action.text, action.locked, action.version)
        session.commitContext(history, next, requireIdle = true, retainDraft = true)
    }

    suspend fun updateContextPolicy(session: ConversationSession, action: ConversationAction.Policy) {
        session.writeContext(retainDraft = true) {
            val policy = action.applyTo(it.contextState.policy)
            it.copy(contextState = it.contextState.copy(policy = policy))
        }
    }

    suspend fun reviseCheckpoint(session: ConversationSession, id: Uuid, text: String?, version: String) {
        val history = ContextHistory(session.committed.value)
        require(history.branchVersion == version && history.checkpoints.any { it.id == id }) { "交接版本已失效" }
        session.commitContext(history, history.state.revise(id, text), requireIdle = true)
    }

    private fun launchCompressionJob(
        session: ConversationSession,
        additionalPrompt: String = "",
        keepRecentMessages: Int = 0,
        debugRequestId: String? = null,
        version: String? = null,
        range: HandoffRange? = null,
        plan: MaintenancePlan? = null,
        start: Long = System.nanoTime(),
        inputs: TurnInputs? = null,
        onResult: (Result<Unit>) -> Unit,
    ): Job {
        val delivered = AtomicBoolean(false)
        val approved = session.committed.value
        var tracking = false
        val deliver = { result: Result<Unit> -> if (delivered.compareAndSet(false, true)) onResult(result) }
        val job = launchCompressingJob(session.id) {
            session.processingStatus.value = context.getString(R.string.chat_page_compressing)
            try {
                val turn = (inputs ?: settingsStore.awaitLoaded().compressionInputs(approved)).compressionContext(
                    approved,
                    live = { settingsStore.settingsFlow.value.liveTurn(session.committed.value, checkNotNull(approved.config), compression = true) },
                    meter = meter,
                )
                turn.scope.research = plan?.research
                tracking = true
                runTrackedCompaction(
                    session = session,
                    target = turn.target,
                    params = turn.scope.binding.params(),
                    keep = keepRecentMessages,
                    instructions = additionalPrompt,
                    diagnostics = diagnostics,
                    debugRequestId = debugRequestId,
                    onRefresh = onRefreshDiagnostics,
                    version = version,
                    range = range,
                    approved = plan,
                    access = turn.scope.binding.access,
                    start = start,
                    meter = turn.meter,
                    validateTarget = session.handoffBinding(turn),
                ) { source, instructions, trace, reserved ->
                    requestFactory.generateCompressionSummary(
                        turn,
                        source.render(),
                        buildCompressPrompt(instructions, targetTokens = source.summaryTarget),
                        trace, reserved,
                    )
                }
                deliver(Result.success(Unit))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (!tracking) diagnostics.progress(debugRequestId, "planning", DebugExecution.FAILED, persisted = false, error = e)
                deliver(Result.failure(e))
            } finally {
                session.processingStatus.value = null
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                if (!tracking) {
                    val outcome = if (cause is CancellationException) DebugExecution.CANCELLED else DebugExecution.FAILED
                    diagnostics.progress(debugRequestId, "planning", outcome, persisted = false, error = cause)
                }
                deliver(Result.failure(cause))
            }
        }
        return session.start(Opening.MAINTENANCE) { job } ?: run {
            job.cancel()
            error("会话正在生成或已变化")
        }
    }
}
