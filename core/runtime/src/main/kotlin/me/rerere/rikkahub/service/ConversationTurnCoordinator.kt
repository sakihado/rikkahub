package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.originalRows
import me.rerere.rikkahub.data.ai.regenerateScope
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.NoticeSource
import me.rerere.rikkahub.data.model.PendingSupplement
import me.rerere.rikkahub.data.model.addCandidate
import me.rerere.rikkahub.data.model.retireOrphanedPending
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.model.execution
import me.rerere.rikkahub.data.model.replyNode
import me.rerere.rikkahub.data.ai.PendingTurnStart
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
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
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.systemPromptSource
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.approvalTarget
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.service.acp.AcpException
import me.rerere.rikkahub.service.acp.AcpFailure
import me.rerere.rikkahub.service.acp.AcpTurnHost

private val logger = java.util.logging.Logger.getLogger("ChatService")

internal class ConversationTurnCoordinator(
    private val host: GenerationHost,
    private val catalog: CatalogSource,
    private val requestFactory: ChatRequestFactory,
    private val sessionManager: ConversationSessionManager,
    private val conversationStore: ConversationRecords,
    private val turnEngine: TurnEngine,
    private val collaboration: SessionCollaboration,
    private val acp: AcpTurnHost,
    private val diagnostics: ChatDiagnostics,
    private val postTurnCoordinator: PostTurnCoordinator,
    private val turnApprovalHandler: (observerId: Uuid) -> TurnApprovalHandler,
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
        failure: ExecutionFailure?,
    ) -> Unit,
    private val clearResumeErrors: (conversationId: Uuid, resumeMessageId: Uuid) -> Unit,
) {
    /** Local user only. No conversion from queued, delegated or approval commands. */
    suspend fun supplement(action: ConversationAction.Supplement): PendingSupplement? =
        supplement(sessionManager, { catalog.current }, action)

    companion object {
        suspend fun supplement(
            sessions: ConversationSessionManager, settings: () -> ConversationCatalog, action: ConversationAction.Supplement,
        ): PendingSupplement? {
            val session = sessions.get(action.target.run.conversationId) ?: return null
            return session.commitSupplement(action) { chat ->
                action.parts == null || !chat.isAwaitingToolApproval ||
                    settings().selectedSource(chat)?.let(action.target.run.source::sameTarget) == true
            }
        }

        internal fun startRegenerate(
            session: ConversationSession,
            messageId: Uuid,
            expectedScope: String,
            debugRequestId: String? = null,
            diagnostics: ChatDiagnostics? = null,
            onUnavailable: () -> Unit = {},
            launchJob: (block: suspend () -> Unit) -> Job,
            ensureInitialized: suspend (ConversationSession) -> Unit = {},
            requireTarget: suspend (Conversation) -> Unit = {},
            runTurn: suspend (ConversationSession, Uuid?, Conversation) -> Unit,
            onDone: suspend () -> Unit = {},
            onError: suspend (Exception) -> Unit = { throw it },
        ): Boolean {
            var stale = false
            val started = session.start(Opening.REGENERATE) {
                fun matches(chat: Conversation): Boolean {
                    val actual = chat.regenerateScope(messageId)
                    if (actual != null && actual == expectedScope) return true
                    diagnostics?.progress(debugRequestId, if (actual == null) "regenerate_unavailable" else "stale_target", DebugExecution.FAILED)
                    if (debugRequestId == null) onUnavailable()
                    return false
                }
                if (session.isInitialized && !matches(session.committed.value)) {
                    stale = true
                    return@start null
                }
                val job = launchJob {
                    try {
                        session.resetReplyId()
                        ensureInitialized(session)
                        requireTarget(session.committed.value)
                        val snapshot = session.committed.value
                        if (!matches(snapshot)) return@launchJob
                        val node = snapshot.getMessageNodeByMessageId(messageId) ?: return@launchJob
                        val regenerate = node.role != MessageRole.USER
                        val confirmed = if (regenerate) snapshot else {
                            session.tryUpdate { current ->
                                if (current !== snapshot && !matches(current)) return@tryUpdate null
                                val index = current.messageNodes.indexOfFirst { it.selectedId == messageId }
                                current.copy(messageNodes = current.messageNodes.take(index + 1))
                            }?.also { session.flush() } ?: return@launchJob
                        }
                        if (session.committed.value.messageNodes != confirmed.messageNodes) return@launchJob
                        runTurn(session, node.id.takeIf { regenerate }, confirmed)
                        onDone()
                    } catch (e: Exception) {
                        onError(e)
                    }
                }

                if (debugRequestId != null && diagnostics != null) {
                    job.invokeOnCompletion { cause -> diagnostics.finishUnstartedGeneration(debugRequestId, cause) }
                }
                job
            }
            if (started == null && !stale) diagnostics?.progress(debugRequestId, "busy", DebugExecution.FAILED)
            return started != null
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
                val settings = catalog.loaded()
                val receipt = queued.debugRequestId
                val editReceipt = queued.editedBy
                val source = session.committed.value
                if (queued.diagnostic != null && (source.config?.acp != null ||
                        !diagnostics.beginQueued(queued, session.id, source.debugScopeKey(settings.localResources(source))))
                ) {
                    diagnostics.progress(receipt, "authorization_changed", DebugExecution.CANCELLED)
                    if (receipt == null) {
                        diagnostics.record(conversationId, "queue", "authorization_changed", requestId = editReceipt)
                    }
                    queued.reply?.completeExceptionally(IllegalStateException("诊断授权或范围已变化，已取消发送"))
                    synchronized(session) {
                        if (session.submittingMessage?.id == queued.id) session.submittingMessage = null
                    }
                    conversationStore.cleanupUnreferencedAttachmentUrls(queued.parts.localFileUrls())
                    return@launchGenerationJob
                }
                // Refuse an incompatible opening before consuming the durable row (including ACP).
                if (queued.searchOnly) checkNotNull(source.config).chatTools(settings.localResources(source), searchOnly = true)
                val previousIds = session.committed.value.messageNodes.mapTo(HashSet()) { it.selectedId }
                val result = if (queued.answer && session.committed.value.driver() == TurnDriver.NATIVE) {
                    acp.send(session, queued) { prepared ->
                        diagnostics.record(conversationId, "initial_flush_ok", "persisted", requestId = receipt ?: editReceipt)
                        runTurn(
                            session,
                            diagnostic = queued.diagnostic,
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

                    if (!queued.answer) diagnostics.progress(receipt, "added", DebugExecution.COMPLETED, persisted = true)
                    if (queued.answer) {
                        runTurn(
                            session,
                            diagnostic = queued.diagnostic,
                            firstSend = firstSend,
                            // A queued, edited or restored input cannot acquire a later grant.
                            grantAtStart = queued.submittedGrant,
                        )
                    } else null
                }

                queued.reply?.completeWith(runCatching {
                    check(result !is TurnOutcome.Failed) { host.text(ChatText.VoiceGenerationFailed) }
                    check(result !is TurnOutcome.AwaitingApproval) {
                        host.text(ChatText.VoiceToolApproval)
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
                reportFailure(session, e, ChatText.SendMessage)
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
            session.returnUncommitted(queued)
        }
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
                    create = { throw ConversationRejected.Missing("Conversation not found") },
                )
                // 加载前不知道是否在等审批；审批后执行完工具，这一轮会自己取走通知
                if (session.committed.value.isAwaitingToolApproval) return@launchGenerationJob
                val notices = session.inbox.takeNotices()
                if (notices.isEmpty()) return@launchGenerationJob
                // 存成 user 节点：重新生成和分支都和普通消息一样
                session.update { it.appendNotices(notices) }
                session.flush()
                // A background notice must never start a CLI or be forwarded as a user prompt.
                if (session.committed.value.driver() == TurnDriver.CLIENT) runTurn(session)
                emitGenerationDone(conversationId)
            } catch (e: ConversationRejected.Missing) {
                logger.warning("sendQueuedNotices: conversation $conversationId not found, dropping notices")
                session.inbox.takeNotices()
            } catch (e: Exception) {
                reportFailure(session, e, ChatText.Generation)
            }
        }
        return job
    }

    // 发送、重新生成和审批失败时报告错误并暂停队列，排队的消息等用户处理完再继续
    suspend fun reportFailure(session: ConversationSession, error: Exception, title: ChatText) {
        if (error is CancellationException) throw error
        session.inbox.pause()
        session.executionIdFor(checkNotNull(kotlinx.coroutines.currentCoroutineContext()[Job]))?.let { owner ->
            session.recordFailure(owner, ExecutionFailure.Operation)
        }
        addError(error, session.id, host.text(title), ExecutionFailure.Operation)
    }

    /** 重新生成用户消息时去掉它之后的节点再回复；重新生成助手消息时在它的节点上新开一个分支 */
    fun regenerateAtMessage(
        conversationId: Uuid,
        messageId: Uuid,
        expectedScope: String,
        diagnostic: DiagnosticDispatch? = null,
    ): Boolean {
        val debugRequestId = diagnostic?.send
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
                    host.text(ChatText.RegenerateMessage),
                    null,
                )
            },
            launchJob = { block -> launchGenerationJob(conversationId, true, block) },
            ensureInitialized = ensureInitialized,
            requireTarget = { catalog.loaded().requireChatTarget(it) },
            runTurn = { targetSession, nodeId, confirmed ->
                runTurn(targetSession, regenerateNodeId = nodeId, diagnostic = diagnostic, confirmed = confirmed)
            },
            onDone = { emitGenerationDone(conversationId) },
            onError = { reportFailure(session, it, ChatText.RegenerateMessage) },
        )
    }

    fun continueFromBreakpoint(conversationId: Uuid, messageId: Uuid, diagnostic: DiagnosticDispatch? = null) {
        val debugRequestId = diagnostic?.send
        val session = sessionManager.get(conversationId) ?: return
        val started = session.startBreakpointJob(messageId, { catalog.current.selectedSource(it) }) { target ->
            val claim = session.claimReply()
            launchGenerationJob(conversationId, true) {
                try {
                    clearResumeErrors(conversationId, messageId)
                    runTurn(session, breakpoint = target, claim = claim, diagnostic = diagnostic)
                    emitGenerationDone(conversationId)
                } catch (e: Exception) {
                    reportFailure(session, e, ChatText.Generation)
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
                    current.continuation(catalog.current.selectedSource(current)).blocksDecision)) {
                receipt.complete(false)
                return receipt
            }
            val hasOtherPendingTools = current.pendingToolCalls.any { it.approvalId != toolCallId }
            val version = session.baseVersion

            val job = session.decide(Opening.APPROVAL, { launchGenerationJob(conversationId, !hasOtherPendingTools, it) }) {
                try {
                    ensureInitialized(session)
                    val handled = turnEngine.resolveToolApproval(session, toolCallId, decision,
                        canDecide = { session.baseVersion == version && !it.continuation(catalog.current.selectedSource(it)).blocksDecision },
                    ) { claim ->
                        receipt.complete(true) // The decision is durable; Web need not wait for another model turn.
                        val replyId = claim.message.id
                        val requestId = diagnostics.continuation(conversationId, replyId)
                        diagnostics.record(conversationId, "tool_approval", if (approved) "approved" else "denied", requestId = requestId)
                        runTurn(session, claim = claim, continuationReceipt = requestId)
                    }
                    receipt.complete(handled)
                    if (handled) emitGenerationDone(conversationId)
                } catch (e: Exception) {
                    reportFailure(session, e, ChatText.ToolApproval)
                }
            }
            job.invokeOnCompletion { receipt.complete(false) }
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
        diagnostic: DiagnosticDispatch? = null,
        continuationReceipt: String? = null,
        external: PreparedTurn? = null,
        firstSend: Boolean = false,
        confirmed: Conversation? = null,
        pendingStart: PendingTurnStart? = null,
        grantAtStart: Uuid? = null,
    ): TurnOutcome {
        val conversationId = session.id
        val debugRequestId = diagnostic?.send ?: continuationReceipt
        val turnToken = diagnostics.nextTurnToken()
        return turnEngine.runTurn(
            session = session,
            turnId = turnToken,
            regenerateNodeId = regenerateNodeId,
            breakpoint = breakpoint,
            claim = claim,
            beforeBegin = { catalog.loaded() },
            confirmed = confirmed,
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
                    host.preview(conversationId, message, senderName)
                }

                override fun onRetrying(turnId: String, attempt: RetryAttempt) {
                    diagnostics.record(conversationId, "agent", "retrying", turnId, debugRequestId)
                    session.processingStatus.value = host.retryStatus(attempt)
                }

                override fun onBackendReturned(turnId: String, reason: AgentFinishReason) {
                    logger.info("runTurn: finished ($reason)")
                    diagnostics.record(conversationId, phase = "agent_returned", kind = reason.debugStage(), turn = turnId, requestId = debugRequestId)
                }

                override suspend fun onGenerationSaved(turnId: String, finished: Conversation, senderName: String) {
                    diagnostics.record(conversationId, "storage", "generation_saved", turnId, debugRequestId)
                    refreshDiagnostics(session, "saved")
                    val preview = finished.messageNodes.lastOrNull { it.currentMessage.id == session.replyMessageId.value }
                        ?.currentMessage?.toText()?.take(50)?.trim().orEmpty()
                    host.saved(conversationId, senderName, preview)
                }

                override fun onGenerationAborted(turnId: String, senderName: String) {
                    host.aborted(conversationId, senderName)
                }

                override fun onAuxiliaryFailure(turnId: String, operation: String, error: Exception) {
                    diagnostics.record(conversationId, "auxiliary", operation, turnId, debugRequestId, error = error)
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
                                logger.log(java.util.logging.Level.SEVERE, "runTurn: out of memory", error)
                                host.recordFailure(error)
                                addError(
                                    IllegalStateException(
                                        "Out of memory while building the request. The conversation likely contains too many " +
                                            "or too large images; remove some of them or start a new conversation.",
                                        error,
                                    ),
                                    conversationId,
                                    host.text(ChatText.Generation),
                                    outcome.terminal(turnId),
                                )
                            }

                            else -> {
                                diagnostics.record(conversationId, outcome.stage, "request_failed", turnId, debugRequestId, error = error)
                                diagnostics.progress(debugRequestId, outcome.stage, DebugExecution.FAILED, error = error)
                                error.printStackTrace()
                                addError(
                                    error,
                                    conversationId,
                                    host.text(ChatText.Generation),
                                    outcome.terminal(turnId),
                                )
                                host.recordFailure(error)
                            }
                        }
                    }
                }
            },
        ) prepare@{ conversation ->
            if (external != null) return@prepare external
            prepareClientTurn(
                session, conversation, turnToken, requestFactory, collaboration, diagnostics,
                snapshot = { catalog.current }, text = host::text,
                claim = claim, regenerateNodeId = regenerateNodeId, pendingStart = pendingStart,
                diagnostic = diagnostic, debugRequestId = debugRequestId, grantAtStart = grantAtStart,
                firstSend = firstSend, remember = catalog::rememberFirstSend,
                refreshDiagnostics = refreshDiagnostics, turnApprovalHandler = turnApprovalHandler,
                completed = postTurnCoordinator::onTurnCompleted,
                warn = {
                    addError(IllegalStateException(host.text(ChatText.ToolsWarning)),
                        conversationId, host.text(ChatText.ToolUnavailable), null)
                },
            )
        }
    }
}

/** All client entries bind the same request, executor table, context checkpoints and settlement. */
internal suspend fun prepareClientTurn(
    session: ConversationSession,
    conversation: Conversation,
    turnToken: String,
    requestFactory: ChatRequestFactory,
    collaboration: SessionCollaboration,
    diagnostics: ChatDiagnostics,
    snapshot: () -> ConversationCatalog,
    text: (ChatText) -> String,
    claim: ReplyClaim?,
    regenerateNodeId: Uuid?,
    pendingStart: PendingTurnStart?,
    grantAtStart: Uuid?,
    completed: suspend (Uuid, Boolean, Conversation, String?) -> Unit,
    diagnostic: DiagnosticDispatch? = null,
    debugRequestId: String? = null,
    firstSend: Boolean = false,
    remember: suspend (Uuid, me.rerere.rikkahub.data.ai.LocalExecutionTarget) -> Unit = { _, _ -> },
    refreshDiagnostics: (ConversationSession, String?) -> Unit = { _, _ -> },
    turnApprovalHandler: (Uuid) -> TurnApprovalHandler = { NoOpTurnApprovalHandler },
    warn: () -> Unit = {},
    executionContext: kotlin.coroutines.CoroutineContext = Dispatchers.IO,
): PreparedTurn {
    val conversationId = session.id
    if (conversation.driver() != TurnDriver.CLIENT) throw AcpException(AcpFailure.TEXT)
    val inputs = snapshot().chatInputs(conversation)
    // A queued send can suspend in the initial flush. Do not let a changed target
    // inherit the receipt checked at dequeue. A user-approved continuation is a new claim.
    if (diagnostic != null) {
        check(diagnostics.isQueuedAuthorized(diagnostic.send, diagnostic.edit, session.id, conversation.debugScopeKey(inputs.resources))) {
            "诊断授权范围已变化，请重新确认"
        }
    }
    val access = conversation.turnAccess(regenerateNodeId, claim, diagnostic, grantAtStart)
    val turn = requestFactory.createContext(
        inputs, conversation,
        live = {
            val settings = snapshot()
            val latest = session.committed.value
            if (diagnostic != null) {
                diagnostics.checkDispatch(latest, settings, diagnostic.send, diagnostic.edit)
            }
            settings.liveTurn(latest, checkNotNull(conversation.config))
        },
        // Tool recall and handoff must use exactly the same cutoff as the backend.
        regenerateNodeId = regenerateNodeId ?: claim?.node?.id,
        replyId = { session.replyMessageId.value },
        allowDelegation = access.canDirect,
        searchOnly = access.searchOnly,
        ownsSearch = { invocation, scope, bound -> session.ownsSearch(turnToken, invocation, scope, bound) },
        pendingStart = pendingStart,
    )
    if (firstSend && turn.bindingIsCurrent()) {
        remember(conversation.assistantId, turn.target)
        session.confirmFirstSend(conversation.assistantId)
    }
    val maintenance = SessionContext(
        session.contextPort(), turn, requestFactory::generateCompressionSummary, text(ChatText.Compressing),
        journal = diagnostics.contextJournal::open,
        onPrepared = { step, budget, history ->
            if (diagnostics.isTracked(conversationId)) {
                val source = turn.role.systemPromptSource(
                    conversation.activeCustomSystemPrompt, conversation.config?.projectPrompt,
                )
                val expanded = turn.compiler?.prompt?.takeIf { it.isNotBlank() && it != source }
                diagnostics.publishShape(conversationId, step.debugShape(turnToken, budget, history, expanded,
                    channel = turn.providerSetting.name, priorChat = turn.chatPrices.totals, priorSummary = turn.summaryPrices.totals))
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
        turn.role.name.ifEmpty { text(ChatText.AssistantPageDefaultAssistant) }
    } else {
        turn.model.displayName
    }
    if (turn.options?.warnUnsupportedTools == true) warn()
    val executors = collaboration.executors(session, access, turn)
    val table = session.bindDispatch(turnToken, turn.target.source, executors.tools)
    val backend = LocalModelBackendAdapter(executionContext + session.subagents) { history ->
        requestFactory.createAgent(
            turn = turn,
            messages = history,
            processingStatus = session.processingStatus,
            takePendingParts = session.inbox::takeNotices,
            executorTools = table,
            prepareContext = maintenance::prepare,
            validateBudget = maintenance::validateBudget,
        )
    }
    return PreparedTurn(
        backend = backend,
        diagnostic = diagnostic != null,
        approvalHandler = if (access.canDirect) turnApprovalHandler(conversationId) else NoOpTurnApprovalHandler,
        senderName = senderName,
        resumeTarget = turn.resumeTarget(table),
        reasoning = turn.options?.reasoning,
        search = turn.options?.resolution?.searchPlan(),
        onDurableStep = maintenance::onDurableStep,
        onCompleted = { committed ->
            completed(
                conversationId, turn.scope.memoryId != null, committed, executors.metadataTarget(committed),
            )
        },
    )
}

internal fun Conversation.appendNotices(notices: List<UIMessagePart.Notice>): Conversation = when {
    notices.isEmpty() -> this
    else -> {
        val input = HistoryInput(InputOrigin.Runtime, notices, noticeSource = NoticeSource.INBOX)
        addCandidate(Uuid.random(), HistoryCandidate.input(input)).retireOrphanedPending()
    }
}

/** The returned revision (or the withdrawn entry) acknowledges storage, not sending. */
internal suspend fun ConversationSession.commitSupplement(
    action: ConversationAction.Supplement,
    allowed: (Conversation) -> Boolean = { true },
): PendingSupplement? {
    val (target, parts, previous) = action
    val saved = commitOriginal(target) { chat ->
        if (allowed(chat)) inbox.supplement(chat, action) else null
    } ?: return null
    if (parts == null) return previous
    val pending = checkNotNull(saved.messageNodes[target.run.position].selectedCandidate).pending
    return if (previous == null) pending.last() else pending.single { it.input.id == previous.input.id }
}

/** Initial local send shares the same persistence barrier for immediate and queued turns. */
internal suspend fun ConversationSession.commitQueuedMessage(queued: QueuedMessage): Boolean {
    flush()
    // 等待中的通知存成用户消息之前的节点：写进回复的话，重新生成时就丢了。
    // 不回复时留在收件箱，这一轮结束后单独开一轮
    val notices = if (queued.answer) inbox.takeNotices() else emptyList()
    val submitted = acceptInput(queued) { it.appendNotices(notices).appendOpening(queued) }
    return queued.answer && submitted.config?.pendingFirstSend == true
}

internal fun Conversation.appendOpening(queued: QueuedMessage) =
    addCandidate(Uuid.random(), HistoryCandidate.input(queued.asHistoryInput())).retireOrphanedPending()

/** Submitting a message is not a binding. Preserve any newer model choice made during setup. */
internal suspend fun ConversationSession.confirmFirstSend(preset: Uuid) {
    tryUpdate { current ->
        val config = current.config ?: return@tryUpdate null
        if (!config.pendingFirstSend || current.assistantId != preset) return@tryUpdate null
        current.copy(config = config.copy(pendingFirstSend = false))
    } ?: return
    flush()
}

/** Only the process-local collaboration owner may install these executors. */
internal fun ChatTurnContext.executorsForTurn(restricted: Boolean) =
    executorTools(if (restricted) allDebugTools else emptySet()).filterNot {
        it.name == ASSIGN_SESSION || it.name == WAIT_BACKGROUND || it.name == END_COLLABORATION
    }

internal fun ChatDiagnostics.checkDispatch(chat: Conversation, settings: ConversationCatalog, send: String?, edit: String?) {
    val resources = settings.localResources(chat, includeLegacyMemory = false)
    check(chat.config?.acp == null && resources.target != null &&
        isQueuedAuthorized(send, edit, chat.id, chat.debugScopeKey(resources))) { "诊断授权范围已变化，请重新确认" }
}

/** Read the opening input of the actual reply, including an early regenerated node. The
 * permission to dispatch *another* conversation never comes from an approval receipt. */
internal class TurnAccess(
    val origin: InputOrigin?, val opening: Uuid?, val diagnostic: Boolean, val regenerated: Boolean,
    val newDirectorGrant: Uuid?, val searchOnly: Boolean = false,
) {
    val canDirect = !diagnostic && !searchOnly && origin == InputOrigin.User
}

internal fun Conversation.turnAccess(
    regenerate: Uuid? = null, claim: ReplyClaim? = null, diagnostic: DiagnosticDispatch? = null,
    grantAtStart: Uuid? = null,
): TurnAccess {
    val reply = regenerate ?: claim?.node?.id ?: replyNode?.id
    val position = if (reply == null) messageNodes.size else messageNodes.indexOfFirst { it.id == reply }
    val opening = messageNodes.getOrNull(position - 1)?.selectedCandidate
    val continued = if (regenerate == null) messageNodes.getOrNull(position)?.selectedCandidate else null
    val origin = opening?.inputOrigin.takeIf { continued == null ||
        !continued.questionRemoved && continued.questionId == opening?.id }
    return TurnAccess(origin, opening?.id, diagnostic != null || continued?.execution?.diagnostic == true,
        regenerate != null, grantAtStart.takeIf { reply == null && origin == InputOrigin.User },
        searchOnly = origin == InputOrigin.User && (opening?.originals?.singleOrNull() as? HistoryInput)?.searchOnly == true)
}
