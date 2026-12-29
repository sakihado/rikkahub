package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.originalRows
import me.rerere.rikkahub.data.ai.SupplementTarget
import me.rerere.rikkahub.data.ai.regenerateScope
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.PendingSupplement
import me.rerere.rikkahub.data.model.addCandidate
import me.rerere.rikkahub.data.model.retireOrphanedPending
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.ai.selectedSource
import me.rerere.rikkahub.data.ai.chatInputs
import me.rerere.rikkahub.data.ai.liveTurn
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import android.app.Application
import android.util.Log
import androidx.annotation.StringRes
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.completeWith
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentProgress
import me.rerere.ai.agent.RetryAttempt
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.ai.requireChatTarget
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.Logging
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.systemPromptSource
import me.rerere.rikkahub.data.datastore.FirstChatModel
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.approvalTarget
import me.rerere.rikkahub.data.model.cancelInterruptedTools
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.model.replyNode
import me.rerere.rikkahub.service.acp.AcpException
import me.rerere.rikkahub.service.acp.AcpFailure
import me.rerere.rikkahub.service.acp.AcpTurnHost
import me.rerere.rikkahub.web.NotFoundException

private const val TAG = "ChatService"

internal class ConversationTurnCoordinator(
    private val context: Application,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val requestFactory: ChatRequestFactory,
    private val sessionManager: ConversationSessionManager,
    private val conversationStore: DatabaseConversationStore,
    private val turnEngine: TurnEngine,
    private val acp: AcpTurnHost,
    private val diagnostics: ChatDiagnostics,
    private val postTurnCoordinator: PostTurnCoordinator,
    private val turnApprovalHandler: (observerId: Uuid, isDelegatedTurn: Boolean) -> TurnApprovalHandler,
    private val refreshDiagnostics: (session: ConversationSession, phase: String?) -> Unit,
    private val ensureInitialized: suspend (ConversationSession) -> Unit,
    private val launchGenerationJob: (
        conversationId: Uuid,
        keepAliveInBackground: Boolean,
        block: suspend () -> Unit,
    ) -> Job,
    private val emitGenerationDone: suspend (Uuid) -> Unit,
    private val addError: (
        error: Throwable,
        conversationId: Uuid?,
        title: String?,
        resumeMessageId: Uuid?,
    ) -> Unit,
    private val clearResumeErrors: (conversationId: Uuid, resumeMessageId: Uuid) -> Unit,
) {
    /** Local user only. No conversion from queued, delegated or approval commands. */
    suspend fun supplement(
        target: SupplementTarget, parts: List<UIMessagePart>?, previous: PendingSupplement? = null,
    ): PendingSupplement? = supplement(sessionManager, { settingsStore.settingsFlow.value }, target, parts, previous)

    companion object {
        suspend fun supplement(
            sessions: ConversationSessionManager, settings: () -> Settings,
            target: SupplementTarget, parts: List<UIMessagePart>?, previous: PendingSupplement? = null,
        ): PendingSupplement? {
            val session = sessions.get(target.run.conversationId) ?: return null
            return session.commitSupplement(target, parts, previous) { chat ->
                parts == null || !chat.isAwaitingToolApproval ||
                    settings().selectedSource(chat)?.let(target.run.source::sameTarget) == true
            }
        }

        internal fun startRegenerate(
            session: ConversationSession,
            messageId: Uuid,
            expectedScope: String? = null,
            debugRequestId: String? = null,
            diagnostics: ChatDiagnostics? = null,
            onUnavailable: () -> Unit = {},
            launchJob: (block: suspend () -> Unit) -> Job,
            ensureInitialized: suspend (ConversationSession) -> Unit = {},
            requireTarget: suspend (Conversation) -> Unit = {},
            runTurn: suspend (ConversationSession, Uuid?) -> Unit,
            onDone: suspend () -> Unit = {},
            onError: (Exception) -> Unit = { throw it },
        ): Boolean {
            synchronized(session) {
                if (session.getJob() != null || session.submittingMessage != null) {
                    diagnostics?.progress(debugRequestId, "busy", DebugExecution.FAILED)
                    return false
                }
                if (session.isInitialized) {
                    val actual = session.committed.value.regenerateScope(messageId)
                    if (actual == null) {
                        diagnostics?.progress(debugRequestId, "regenerate_unavailable", DebugExecution.FAILED)
                        if (debugRequestId == null) onUnavailable()
                        return false
                    }
                    if (expectedScope != null && actual != expectedScope) {
                        diagnostics?.progress(debugRequestId, "stale_target", DebugExecution.FAILED)
                        return false
                    }
                }
                val job = launchJob {
                    try {
                        session.resetReplyId()
                        ensureInitialized(session)
                        val initial = session.committed.value
                        if (initial.config?.acp != null) throw AcpException(AcpFailure.TEXT)
                        val initialScope = initial.regenerateScope(messageId)
                        if (initialScope == null) {
                            diagnostics?.progress(debugRequestId, "regenerate_unavailable", DebugExecution.FAILED)
                            if (debugRequestId == null) onUnavailable()
                            return@launchJob
                        }
                        if (expectedScope != null && initialScope != expectedScope) {
                            diagnostics?.progress(debugRequestId, "stale_target", DebugExecution.FAILED)
                            return@launchJob
                        }
                        val targetScope = expectedScope ?: initialScope
                        requireTarget(session.committed.value)
                        val node = session.committed.value.getMessageNodeByMessageId(messageId)
                            ?: return@launchJob

                        if (session.committed.value.regenerateScope(messageId) != targetScope) {
                            diagnostics?.progress(debugRequestId, "stale_target", DebugExecution.FAILED)
                            return@launchJob
                        }
                        if (node.role == MessageRole.USER) {
                            session.tryUpdate { conversation ->
                                if (conversation.regenerateScope(messageId) != targetScope) return@tryUpdate null
                                val index = conversation.messageNodes.indexOfFirst { it.id == node.id }
                                if (index == -1 || conversation.messageNodes[index].selectedId != messageId) return@tryUpdate null
                                conversation.copy(messageNodes = conversation.messageNodes.take(index + 1))
                            } ?: run {
                                diagnostics?.progress(debugRequestId, "stale_target", DebugExecution.FAILED)
                                return@launchJob
                            }
                            session.flush()
                            val stillTarget = session.committed.value.let { current ->
                                val index = current.messageNodes.indexOfFirst { it.id == node.id }
                                index == current.messageNodes.lastIndex && current.messageNodes[index].selectedId == messageId
                            }
                            if (!stillTarget) {
                                diagnostics?.progress(debugRequestId, "stale_target", DebugExecution.FAILED)
                                return@launchJob
                            }
                            runTurn(session, null)
                        } else {
                            runTurn(session, node.id)
                        }

                        onDone()
                    } catch (e: Exception) {
                        onError(e)
                    }
                }

                if (debugRequestId != null && diagnostics != null) {
                    job.invokeOnCompletion { cause -> diagnostics.finishUnstartedGeneration(debugRequestId, cause) }
                }
                session.setJob(job, cancelPrevious = false)
                return true
            }
        }
    }

    fun sendQueuedMessage(session: ConversationSession, queued: QueuedMessage): Job {
        val conversationId = session.id
        diagnostics.record(
            targetId = conversationId,
            phase = "accepted",
            kind = "received",
            requestId = queued.debugRequestId,
        )
        refreshDiagnostics(session, "accepted")
        // 新消息开始初始化前就清掉旧回复，初始化失败或任务启动前取消也不能留下旧预览。
        session.resetReplyId()
        val job = launchGenerationJob(
            conversationId,
            queued.answer,
        ) {
            try {
                ensureInitialized(session)
                val settings = settingsStore.awaitLoaded()
                val receipt = queued.debugRequestId
                val editReceipt = queued.editedBy
                val source = session.committed.value
                if (queued.isDelegated && !diagnostics.beginQueued(
                        sendRequestId = receipt,
                        editRequestId = editReceipt,
                        target = session.id,
                        scope = source.debugScopeKey(settings.localResources(source)),
                    )
                ) {
                    diagnostics.progress(receipt, "authorization_changed", DebugExecution.CANCELLED)
                    if (receipt == null) {
                        diagnostics.record(conversationId, "queue", "authorization_changed", requestId = editReceipt)
                    }
                    queued.reply?.completeExceptionally(IllegalStateException("诊断授权或范围已变化，已取消发送"))
                    synchronized(session) {
                        if (session.submittingMessage?.id == queued.id) session.submittingMessage = null
                    }
                    conversationStore.cleanupQueuedAttachments(queued)
                    return@launchGenerationJob
                }
                val previousIds = session.committed.value.messageNodes.mapTo(HashSet()) { it.selectedId }
                val result = if (queued.answer && session.committed.value.config?.acp != null) {
                    acp.send(session, queued) { prepared ->
                        diagnostics.record(conversationId, "initial_flush_ok", "persisted", requestId = receipt ?: editReceipt)
                        runTurn(
                            session,
                            debugRequestId = receipt,
                            editRequestId = editReceipt,
                            delegated = queued.isDelegated,
                            external = prepared,
                        )
                    }
                } else {
                    val firstSend = session.commitQueuedMessage(queued)
                    diagnostics.record(
                        targetId = conversationId,
                        phase = "initial_flush_ok",
                        kind = "persisted",
                        requestId = receipt ?: editReceipt,
                    )
                    refreshDiagnostics(session, "state_created")
                    session.submittingMessage = null

                    if (!queued.answer) diagnostics.progress(receipt, "added", DebugExecution.COMPLETED, persisted = true)
                    if (queued.answer) {
                        runTurn(
                            session,
                            debugRequestId = receipt,
                            editRequestId = editReceipt,
                            delegated = queued.isDelegated,
                            firstSend = firstSend,
                        )
                    } else null
                }

                queued.reply?.completeWith(runCatching {
                    check(result !is TurnOutcome.Failed) { context.getString(R.string.chat_page_voice_generation_failed) }
                    check(result !is TurnOutcome.AwaitingApproval) {
                        context.getString(R.string.chat_page_voice_tool_approval)
                    }
                    session.committed.value.messageNodes.filter { it.selectedId !in previousIds }
                        .flatMap { it.selectedCandidate?.originalRows() ?: listOf(it.currentMessage) }
                        .filter { it.role == MessageRole.ASSISTANT }
                        .joinToString("\n") { it.toText() }
                })
                // Voice owns playback, including when its observer has already left the page.
                // The ordinary autoplay collector must not read a late voice reply again.
                if (queued.reply == null) emitGenerationDone(conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) {
                    queued.reply?.completeExceptionally(e)
                    throw e
                }
                diagnostics.record(
                    targetId = conversationId,
                    phase = "error",
                    kind = "exception",
                    requestId = queued.debugRequestId,
                    error = e,
                )
                queued.debugRequestId?.let { requestId ->
                    diagnostics.progress(requestId, "submit", DebugExecution.FAILED, error = e)
                }
                refreshDiagnostics(session, "error")
                queued.reply?.completeExceptionally(e)
                e.printStackTrace()
                reportFailure(session, e, R.string.error_title_send_message)
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                queued.reply?.completeExceptionally(cause)
                diagnostics.progress(
                    queued.debugRequestId,
                    "job_ended",
                    if (cause is CancellationException) DebugExecution.CANCELLED else DebugExecution.FAILED,
                    error = cause,
                )
            }
            synchronized(session) {
                if (session.submittingMessage?.id == queued.id) session.submittingMessage = null
            }
        }
        session.setJob(job)
        return job
    }

    /** 只有通知在等时开的一轮：通知存成一个 user 节点，模型的回复是它的下一个节点 */
    fun sendQueuedNotices(session: ConversationSession): Job {
        val conversationId = session.id
        session.resetReplyId()
        val job = launchGenerationJob(conversationId, true) {
            try {
                // 通知来自已经开始过的会话；会话刚被删除时不能重新创建
                session.initialize(
                    load = { conversationStore.loadConversation(conversationId) },
                    create = { throw NotFoundException("Conversation not found") },
                )
                // 加载前不知道是否在等审批；审批后执行完工具，这一轮会自己取走通知
                if (session.committed.value.isAwaitingToolApproval) return@launchGenerationJob
                val notices = session.inbox.takeNotices()
                if (notices.isEmpty()) return@launchGenerationJob
                // 存成 user 节点：重新生成和分支都和普通消息一样
                session.update { it.appendNotices(notices, session.usesOriginals) }
                session.flush()
                // A background notice must never start a CLI or be forwarded as a user prompt.
                if (session.committed.value.config?.acp == null) runTurn(session)
                emitGenerationDone(conversationId)
            } catch (e: NotFoundException) {
                Log.w(TAG, "sendQueuedNotices: conversation $conversationId not found, dropping notices")
                session.inbox.takeNotices()
            } catch (e: Exception) {
                reportFailure(session, e, R.string.error_title_generation)
            }
        }
        session.setJob(job)
        return job
    }

    // 发送、重新生成和审批失败时报告错误并暂停队列，排队的消息等用户处理完再继续
    fun reportFailure(session: ConversationSession, error: Exception, @StringRes title: Int) {
        if (error is CancellationException) throw error
        session.inbox.pause()
        addError(error, session.id, context.getString(title), null)
    }

    /** 重新生成用户消息时去掉它之后的节点再回复；重新生成助手消息时在它的节点上新开一个分支 */
    fun regenerateAtMessage(
        conversationId: Uuid,
        messageId: Uuid,
        expectedScope: String? = null,
        debugRequestId: String? = null,
    ): Boolean {
        val session = sessionManager.getOrCreate(conversationId)
        return startRegenerate(
            session = session,
            messageId = messageId,
            expectedScope = expectedScope,
            debugRequestId = debugRequestId,
            diagnostics = diagnostics,
            onUnavailable = {
                addError(
                    IllegalStateException("原提问已删除或当前消息无法重新生成"),
                    conversationId,
                    context.getString(R.string.error_title_regenerate_message),
                    null,
                )
            },
            launchJob = { block -> launchGenerationJob(conversationId, true, block) },
            ensureInitialized = ensureInitialized,
            requireTarget = { settingsStore.awaitLoaded().requireChatTarget(it) },
            runTurn = { targetSession, nodeId ->
                runTurn(targetSession, regenerateNodeId = nodeId, debugRequestId = debugRequestId)
            },
            onDone = { emitGenerationDone(conversationId) },
            onError = { reportFailure(session, it, R.string.error_title_regenerate_message) },
        )
    }

    fun continueFromBreakpoint(conversationId: Uuid, messageId: Uuid, debugRequestId: String? = null) {
        val session = sessionManager.get(conversationId) ?: return
        val started = session.startBreakpointJob(messageId, { settingsStore.settingsFlow.value.selectedSource(it) }) { target ->
            val claim = session.claimReply()
            launchGenerationJob(conversationId, true) {
                try {
                    clearResumeErrors(conversationId, messageId)
                    runTurn(session, breakpoint = target, claim = claim, debugRequestId = debugRequestId)
                    emitGenerationDone(conversationId)
                } catch (e: Exception) {
                    reportFailure(session, e, R.string.error_title_generation)
                }
            }.also { trackGeneration(it, debugRequestId) }
        }
        if (!started) diagnostics.progress(debugRequestId, "breakpoint_changed", DebugExecution.FAILED)
    }

    // runTurn owns completed, failed and waiting receipts. Only settle jobs that ended before it ran.
    private fun trackGeneration(job: Job, requestId: String?) {
        if (requestId == null) return
        job.invokeOnCompletion { cause ->
            diagnostics.finishUnstartedGeneration(requestId, cause)
        }
    }

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String,
        answer: String?,
    ): Deferred<Boolean> {
        val session = sessionManager.getOrCreate(conversationId)
        val decision = when {
            !approved -> ToolApprovalState.Denied(reason)
            answer != null -> ToolApprovalState.Answered(answer)
            else -> ToolApprovalState.Approved
        }
        val receipt = CompletableDeferred<Boolean>()
        synchronized(session) {
            val current = session.committed.value
            if (session.isInitialized && (current.approvalTarget(toolCallId, decision) == null ||
                    current.continuation(settingsStore.settingsFlow.value.selectedSource(current)).blocksDecision)) {
                receipt.complete(false)
                return receipt
            }
            val previousJob = session.getJob()
            val hasOtherPendingTools = current.pendingToolCalls.any { it.approvalId != toolCallId }
            val version = session.baseVersion

            val job = launchGenerationJob(conversationId, !hasOtherPendingTools) {
                try {
                    afterPreviousGeneration(previousJob) {
                        ensureInitialized(session)
                        val handled = turnEngine.resolveToolApproval(session, toolCallId, decision,
                            canDecide = { session.baseVersion == version && !it.continuation(settingsStore.settingsFlow.value.selectedSource(it)).blocksDecision },
                        ) { claim ->
                            receipt.complete(true) // The decision is durable; Web need not wait for another model turn.
                            val replyId = claim.message.id
                            val requestId = diagnostics.continuation(conversationId, replyId)
                            diagnostics.record(conversationId, "tool_approval", if (approved) "approved" else "denied", requestId = requestId)
                            runTurn(session, claim = claim, debugRequestId = requestId)
                        }
                        receipt.complete(handled)
                        if (handled) emitGenerationDone(conversationId)
                    }
                } catch (e: Exception) {
                    reportFailure(session, e, R.string.error_title_tool_approval)
                }
            }
            job.invokeOnCompletion { receipt.complete(false) }
            session.setJob(job, cancelPrevious = false)
        }
        return receipt
    }

    /**
     * 生成一轮回复：委托 [TurnEngine] 驱动已选后端，把结构化事件归约至 [ConversationSession]。
     */
    suspend fun runTurn(
        session: ConversationSession,
        regenerateNodeId: Uuid? = null,
        breakpoint: UIMessage? = null,
        claim: ReplyClaim? = null,
        debugRequestId: String? = null,
        editRequestId: String? = null,
        delegated: Boolean = debugRequestId != null || editRequestId != null,
        external: PreparedTurn? = null,
        firstSend: Boolean = false,
    ): TurnOutcome {
        val conversationId = session.id
        val turnToken = diagnostics.nextTurnToken()
        return turnEngine.runTurn(
            session = session,
            turnId = turnToken,
            regenerateNodeId = regenerateNodeId,
            breakpoint = breakpoint,
            claim = claim,
            beforeBegin = { settingsStore.awaitLoaded() },
            approvalHandler = turnApprovalHandler(conversationId, delegated),
            callbacks = object : TurnCallbacks {
                override fun onTurnAccepted(turnId: String, stage: String) {
                    diagnostics.progress(debugRequestId, stage)
                    diagnostics.record(conversationId, phase = "running", kind = "accepted", turn = turnId, requestId = debugRequestId)
                    refreshDiagnostics(session, "running")
                }

                override fun onProgress(turnId: String, progress: AgentProgress, stage: String) {
                    if (!diagnostics.isTracked(conversationId) && debugRequestId == null) return
                    diagnostics.progress(debugRequestId, stage)
                    diagnostics.record(conversationId, "agent", stage, turnId, debugRequestId)
                    refreshDiagnostics(session, stage)
                }

                override fun onPreview(turnId: String, message: UIMessage, senderName: String) {
                    appEventBus.tryEmit(AppEvent.ChatGenerationUpdate(conversationId, message, senderName))
                }

                override fun onRetrying(turnId: String, attempt: RetryAttempt) {
                    diagnostics.record(conversationId, "agent", "retrying", turnId, debugRequestId)
                    logRetry(attempt)
                    session.processingStatus.value = retryStatus(attempt)
                }

                override fun onBackendReturned(turnId: String, reason: AgentFinishReason) {
                    Log.i(TAG, "runTurn: finished ($reason)")
                    diagnostics.record(conversationId, phase = "agent_returned", kind = reason.debugStage(), turn = turnId, requestId = debugRequestId)
                }

                override suspend fun onGenerationSaved(turnId: String, finished: Conversation, senderName: String) {
                    diagnostics.record(conversationId, "storage", "generation_saved", turnId, debugRequestId)
                    refreshDiagnostics(session, "saved")
                    appEventBus.emit(
                        AppEvent.ChatGenerationEnded(
                            conversationId = conversationId,
                            senderName = senderName,
                            contentPreview = finished.messageNodes.lastOrNull { it.currentMessage.id == session.replyMessageId.value }
                                ?.currentMessage?.toText()?.take(50)?.trim().orEmpty(),
                        )
                    )
                }

                override fun onGenerationAborted(turnId: String, senderName: String) {
                    appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
                }

                override fun onOutcome(turnId: String, outcome: TurnOutcome, generatedReplyId: Uuid?) {
                    when (outcome) {
                        is TurnOutcome.Settled -> {
                            val execution = outcome.debugExecution()
                            val stageName = outcome.debugStage()
                            val reply = if (debugRequestId != null && generatedReplyId != null) {
                                session.committed.value.getMessageNodeByMessageId(generatedReplyId)?.currentMessage
                                    ?.takeIf { it.id == generatedReplyId && it.role == MessageRole.ASSISTANT }?.toText()
                            } else null
                            diagnostics.record(conversationId, "turn", stageName, turnId, debugRequestId)
                            diagnostics.progress(debugRequestId, stageName, execution, generatedReplyId, reply, persisted = true)
                        }

                        is TurnOutcome.Cancelled -> {
                            diagnostics.record(conversationId, outcome.stage, "cancelled", turnId, debugRequestId)
                            diagnostics.progress(debugRequestId, outcome.stage, DebugExecution.CANCELLED)
                        }

                        is TurnOutcome.Failed -> when (val error = outcome.error) {
                            is OutOfMemoryError -> {
                                diagnostics.record(conversationId, outcome.stage, "request_failed", turnId, debugRequestId, error = error)
                                diagnostics.progress(debugRequestId, outcome.stage, DebugExecution.FAILED, error = error)
                                Log.e(TAG, "runTurn: out of memory", error)
                                Logging.log(TAG, "runTurn: $error")
                                addError(
                                    IllegalStateException(
                                        "Out of memory while building the request. The conversation likely contains too many " +
                                            "or too large images; remove some of them or start a new conversation.",
                                        error,
                                    ),
                                    conversationId,
                                    context.getString(R.string.error_title_generation),
                                    null,
                                )
                            }

                            else -> {
                                diagnostics.record(conversationId, outcome.stage, "request_failed", turnId, debugRequestId, error = error)
                                diagnostics.progress(debugRequestId, outcome.stage, DebugExecution.FAILED, error = error)
                                error.printStackTrace()
                                addError(
                                    error,
                                    conversationId,
                                    context.getString(R.string.error_title_generation),
                                    outcome.resumeMessageId,
                                )
                                Logging.log(TAG, "runTurn: $error")
                                Logging.log(TAG, error.stackTraceToString())
                            }
                        }
                    }
                }
            },
        ) prepare@{ conversation ->
            if (external != null) return@prepare external
            if (conversation.config?.acp != null) throw AcpException(AcpFailure.TEXT)
            val inputs = settingsStore.settingsFlow.value.chatInputs(conversation)
            // A queued send can suspend in the initial flush. Do not let a changed target
            // inherit the receipt checked at dequeue. A user-approved continuation is a new claim.
            if ((debugRequestId != null || editRequestId != null) && claim == null) {
                check(diagnostics.isQueuedAuthorized(debugRequestId, editRequestId, session.id, conversation.debugScopeKey(inputs.resources))) {
                    "诊断授权范围已变化，请重新确认"
                }
            }
            val turn = requestFactory.createContext(
                inputs, conversation,
                live = { settingsStore.settingsFlow.value.liveTurn(session.committed.value, checkNotNull(conversation.config)) },
                // Tool recall and handoff must use exactly the same cutoff as the backend.
                regenerateNodeId = regenerateNodeId ?: claim?.node?.id,
                replyId = { session.replyMessageId.value },
                allowDelegation = !delegated,
            )
            if (firstSend && turn.bindingIsCurrent()) {
                settingsStore.update { it.rememberFirstSend(conversation.assistantId, turn.target) }
                session.confirmFirstSend(conversation.assistantId)
            }
            val maintenance = SessionContext(
                session, turn, requestFactory::generateCompressionSummary, context.getString(R.string.chat_page_compressing),
                onPrepared = { step, budget, history ->
                    if (diagnostics.isTracked(conversationId)) {
                        val source = turn.role.systemPromptSource(
                            conversation.activeCustomSystemPrompt, conversation.config?.projectPrompt,
                        )
                        val expanded = turn.compiler?.prompt?.takeIf { it.isNotBlank() && it != source }
                        diagnostics.publishShape(conversationId, step.debugShape(turnToken, budget, history, expanded, channel = turn.providerSetting.name))
                        diagnostics.recordProjectedStep(conversationId, turnToken, step.toSanitizedProjectedJson(turnToken))
                    }
                },
            ) { kind, count ->
                diagnostics.record(conversationId, "context", kind, turnToken, debugRequestId, count = count)
            }
            diagnostics.record(
                targetId = conversationId,
                phase = "state_created",
                kind = "context_ready",
                turn = turnToken,
                requestId = debugRequestId,
            )
            refreshDiagnostics(session, "context_ready")
            val senderName = if (inputs.useRoleName) {
                turn.role.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
            } else {
                turn.model.displayName
            }
            warnIfToolsUnavailable(turn, conversationId)
            val executors = turn.executorTools(if (!delegated) emptySet() else allDebugTools)
            val backend = LocalModelBackendAdapter(Dispatchers.IO + session.subagents) { history ->
                requestFactory.createAgent(
                    turn = turn,
                    messages = history,
                    processingStatus = session.processingStatus,
                    takePendingParts = session.inbox::takeNotices,
                    executorTools = executors,
                    prepareContext = maintenance::prepare,
                    validateBudget = maintenance::validateBudget,
                )
            }
            PreparedTurn(
                backend = backend,
                senderName = senderName,
                resumeTarget = turn.resumeTarget(executors),
                onDurableStep = maintenance::onDurableStep,
                onCompleted = { committed ->
                    postTurnCoordinator.onTurnCompleted(conversationId, turn.scope.memoryId != null, committed)
                },
            )
        }
    }

    // 模型不支持工具调用时，搜索和 MCP 工具都不会生效，提醒一下
    private fun warnIfToolsUnavailable(turn: ChatTurnContext, conversationId: Uuid) {
        if (turn.options?.warnUnsupportedTools == true) {
            addError(
                IllegalStateException(context.getString(R.string.tools_warning)),
                conversationId,
                context.getString(R.string.error_title_tool_unavailable),
                null,
            )
        }
    }

    private fun logRetry(attempt: RetryAttempt) {
        Log.w(
            TAG,
            "Provider connection failed, retrying in ${attempt.delay} (${attempt.retry}/${attempt.maxRetries})",
            attempt.cause,
        )
    }

    private fun retryStatus(attempt: RetryAttempt): String {
        val reason = when (attempt.cause) {
            is UnknownHostException -> R.string.chat_generation_network_unknown_host
            is SocketTimeoutException -> R.string.chat_generation_network_timeout
            is ConnectException, is NoRouteToHostException -> R.string.chat_generation_network_unreachable
            else -> R.string.chat_generation_network_disconnected
        }
        return context.getString(
            R.string.chat_generation_network_retrying,
            context.getString(reason),
            attempt.retry,
            attempt.maxRetries,
        )
    }
}

private fun Conversation.appendNotices(notices: List<UIMessagePart.Notice>, originals: Boolean): Conversation = when {
    notices.isEmpty() -> this
    originals -> addCandidate(Uuid.random(), HistoryCandidate.input(HistoryInput(InputOrigin.Runtime, notices)))
        .retireOrphanedPending()
    else -> copy(messageNodes = messageNodes + UIMessage(role = MessageRole.USER, parts = notices).toMessageNode())
}

/** The returned revision (or the withdrawn entry) acknowledges storage, not sending. */
internal suspend fun ConversationSession.commitSupplement(
    target: SupplementTarget, parts: List<UIMessagePart>?, previous: PendingSupplement? = null,
    allowed: (Conversation) -> Boolean = { true },
): PendingSupplement? {
    if (!usesOriginals) return null
    val saved = commitOriginal(target) { chat ->
        if (allowed(chat)) inbox.supplement(chat, target, previous, parts) else null
    } ?: return null
    val pending = checkNotNull(saved.replyNode?.selectedCandidate).pending
    return when {
        previous == null -> pending.last()
        parts == null -> previous
        else -> pending.single { it.input.id == previous.input.id }
    }
}

/** Initial local send shares the same persistence barrier for immediate and queued turns. */
internal suspend fun ConversationSession.commitQueuedMessage(queued: QueuedMessage): Boolean {
    tryUpdate { it.cancelInterruptedTools() }
    flush()
    // 等待中的通知存成用户消息之前的节点：写进回复的话，重新生成时就丢了。
    // 不回复时留在收件箱，这一轮结束后单独开一轮
    val notices = if (queued.answer) inbox.takeNotices() else emptyList()
    val submitted = update {
        val base = it.appendNotices(notices, usesOriginals)
        if (usesOriginals) base.addCandidate(Uuid.random(), HistoryCandidate.input(queued.asHistoryInput()))
            .retireOrphanedPending()
        else base.copy(messageNodes = base.messageNodes + queued.asUserMessage().toMessageNode())
    }
    flush()
    return queued.answer && submitted.config?.pendingFirstSend == true
}

/** Submitting a message is not a binding. Preserve any newer model choice made during setup. */
internal suspend fun ConversationSession.confirmFirstSend(preset: Uuid) {
    tryUpdate { current ->
        val config = current.config ?: return@tryUpdate null
        if (!config.pendingFirstSend || current.assistantId != preset) return@tryUpdate null
        current.copy(config = config.copy(pendingFirstSend = false))
    } ?: return
    flush()
}

internal fun Settings.rememberFirstSend(preset: Uuid, target: LocalExecutionTarget): Settings {
    val actual = FirstChatModel(target.model.id, target.setting.id)
    return copy(firstChatModels = firstChatModels + (preset to actual))
}

/** The diagnostic audit marker changes only metadata. Queued and immediate sends share this path. */
internal fun QueuedMessage.asUserMessage() = UIMessage(
    role = MessageRole.USER,
    parts = parts.markDebugSource(editedBy ?: debugRequestId),
)
