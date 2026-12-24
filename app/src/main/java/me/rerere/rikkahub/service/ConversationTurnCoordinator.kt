package me.rerere.rikkahub.service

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
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.prepareForResume
import me.rerere.common.android.Logging
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.systemPromptSource
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.conversationHandoff
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.approvalTarget
import me.rerere.rikkahub.data.model.cancelInterruptedTools
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.updateMessageById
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
    private val mcpManager: McpManager,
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
                if (receipt != null && !diagnostics.beginQueued(receipt, session.id, session.committed.value.debugScopeKey(settings))) {
                    diagnostics.progress(receipt, "authorization_changed", DebugExecution.CANCELLED)
                    conversationStore.cleanupQueuedAttachments(queued)
                    return@launchGenerationJob
                }
                val previousIds = session.committed.value.currentMessages.mapTo(HashSet()) { it.id }
                val result = if (queued.answer && session.committed.value.config?.acp != null) {
                    acp.send(session, queued) { prepared ->
                        diagnostics.record(conversationId, "initial_flush_ok", "persisted", requestId = receipt)
                        runTurn(session, debugRequestId = receipt, external = prepared)
                    }
                } else {
                    finishInterruptedPendingTools(session)
                    // 等待中的通知存成用户消息之前的节点：写进回复的话，重新生成时就丢了。
                    // 不回复时留在收件箱，这一轮结束后单独开一轮
                    val notices = if (queued.answer) session.inbox.takeNotices() else emptyList()
                    session.update {
                        it.copy(
                            messageNodes = it.messageNodes +
                                listOfNotNull(notices.takeIf { n -> n.isNotEmpty() }?.toNoticeNode()) +
                                queued.asUserMessage().toMessageNode(),
                        )
                    }
                    session.flush()
                    diagnostics.record(
                        targetId = conversationId,
                        phase = "initial_flush_ok",
                        kind = "persisted",
                        requestId = queued.debugRequestId,
                    )
                    refreshDiagnostics(session, "state_created")
                    session.submittingMessage = null

                    if (!queued.answer) diagnostics.progress(queued.debugRequestId, "added", DebugExecution.COMPLETED, persisted = true)
                    if (queued.answer) runTurn(session, debugRequestId = queued.debugRequestId) else null
                }

                queued.reply?.completeWith(runCatching {
                    check(result !is TurnOutcome.Failed) { context.getString(R.string.chat_page_voice_generation_failed) }
                    check(result !is TurnOutcome.AwaitingApproval) {
                        context.getString(R.string.chat_page_voice_tool_approval)
                    }
                    session.committed.value.currentMessages
                        .filter { it.id !in previousIds && it.role == MessageRole.ASSISTANT }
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
                session.update { it.copy(messageNodes = it.messageNodes + notices.toNoticeNode()) }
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

    private fun List<UIMessagePart.Notice>.toNoticeNode() =
        UIMessage(role = MessageRole.USER, parts = this).toMessageNode()

    // 发送、重新生成和审批失败时报告错误并暂停队列，排队的消息等用户处理完再继续
    fun reportFailure(session: ConversationSession, error: Exception, @StringRes title: Int) {
        if (error is CancellationException) throw error
        session.inbox.pause()
        addError(error, session.id, context.getString(title), null)
    }

    /** 重新生成用户消息时去掉它之后的节点再回复；重新生成助手消息时在它的节点上新开一个分支 */
    fun regenerateAtMessage(conversationId: Uuid, messageId: Uuid, debugRequestId: String? = null) {
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            val previousJob = session.getJob()
            val job = launchGenerationJob(conversationId, true) {
                try {
                    previousJob?.join()
                    session.resetReplyId()
                    ensureInitialized(session)
                    if (session.committed.value.config?.acp != null) throw AcpException(AcpFailure.TEXT)
                    val node = session.committed.value.getMessageNodeByMessageId(messageId)
                        ?: return@launchGenerationJob

                    if (node.role == MessageRole.USER) {
                        session.tryUpdate { conversation ->
                            val index = conversation.messageNodes.indexOfFirst { it.id == node.id }
                            // 查找之后这条消息被删掉了
                            if (index == -1) return@tryUpdate null
                            conversation.copy(messageNodes = conversation.messageNodes.take(index + 1))
                        } ?: return@launchGenerationJob
                        session.flush()
                        runTurn(session, debugRequestId = debugRequestId)
                    } else {
                        runTurn(session, regenerateNodeId = node.id, debugRequestId = debugRequestId)
                    }

                    emitGenerationDone(conversationId)
                } catch (e: Exception) {
                    reportFailure(session, e, R.string.error_title_regenerate_message)
                }
            }

            trackGeneration(job, debugRequestId)
            session.setJob(job)
        }
    }

    fun continueFromBreakpoint(conversationId: Uuid, messageId: Uuid, debugRequestId: String? = null) {
        val session = sessionManager.get(conversationId) ?: return
        val started = session.startBreakpointJob(messageId) { target ->
            launchGenerationJob(conversationId, true) {
                try {
                    val updated = session.tryUpdate { conversation ->
                        if (conversation.config?.acp != null) throw AcpException(AcpFailure.TEXT)
                        val node = conversation.messageNodes.lastOrNull() ?: return@tryUpdate null
                        if (node.currentMessage != target) return@tryUpdate null
                        val prepared = target.prepareForResume() ?: return@tryUpdate null
                        conversation.upsertMessage(node.id, prepared)
                    } ?: return@launchGenerationJob
                    session.flush()
                    clearResumeErrors(conversationId, messageId)
                    if (!updated.isAwaitingToolApproval) {
                        runTurn(session, resumeMessageId = messageId, debugRequestId = debugRequestId)
                        emitGenerationDone(conversationId)
                    } else {
                        diagnostics.progress(debugRequestId, "waiting_approval", DebugExecution.WAITING_APPROVAL, messageId, persisted = true)
                    }
                } catch (e: Exception) {
                    // Preparation/persistence can fail before runTurn owns the message.
                    session.update { conversation ->
                        conversation.updateMessageById(messageId) { message ->
                            if (message.stopReason == AssistantStopReason.RUNNING) {
                                message.copy(
                                    stopReason = if (e is CancellationException) {
                                        AssistantStopReason.CANCELLED
                                    } else {
                                        AssistantStopReason.ERROR
                                    }
                                )
                            } else {
                                message
                            }
                        }
                    }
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
            if (session.isInitialized && session.committed.value.approvalTarget(toolCallId, decision) == null) {
                receipt.complete(false)
                return receipt
            }
            val previousJob = session.getJob()
            val hasOtherPendingTools = session.committed.value.currentMessages.any { message ->
                message.getTools().any { it.isPending && it.toolCallId != toolCallId }
            }

            val job = launchGenerationJob(conversationId, !hasOtherPendingTools) {
                try {
                    afterPreviousGeneration(previousJob) {
                        ensureInitialized(session)
                        val handled = turnEngine.resolveToolApproval(session, toolCallId, decision) { updated ->
                            receipt.complete(true) // The decision is durable; Web need not wait for another model turn.
                            val replyId = updated.messageNodes.lastOrNull()?.currentMessage?.id
                            val requestId = diagnostics.continuation(conversationId, replyId)
                            diagnostics.record(conversationId, "tool_approval", if (approved) "approved" else "denied", requestId = requestId)
                            runTurn(session, debugRequestId = requestId)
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
        resumeMessageId: Uuid? = null,
        debugRequestId: String? = null,
        external: PreparedTurn? = null,
    ): TurnOutcome {
        val conversationId = session.id
        val turnToken = diagnostics.nextTurnToken()
        var settings: Settings? = null
        return turnEngine.runTurn(
            session = session,
            turnId = turnToken,
            regenerateNodeId = regenerateNodeId,
            resumeMessageId = resumeMessageId,
            beforeBegin = { settings = settingsStore.awaitLoaded() },
            approvalHandler = turnApprovalHandler(conversationId, debugRequestId != null),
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
                            contentPreview = finished.currentMessages.lastOrNull()?.toText()?.take(50)?.trim() ?: "",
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
                            is InvalidMcpServerNamesException -> {
                                diagnostics.record(conversationId, outcome.stage, "context_failed", turnId, debugRequestId, error = error)
                                diagnostics.progress(debugRequestId, outcome.stage, DebugExecution.FAILED, error = error)
                                addError(
                                    IllegalStateException(
                                        context.getString(R.string.error_mcp_invalid_server_name, error.names.joinToString(", "))
                                    ),
                                    conversationId,
                                    null,
                                    null,
                                )
                            }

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
            val loadedSettings = checkNotNull(settings)
            val boundWorkspace = loadedSettings.getAssistantOf(conversation).workspaceId
            val turn = requestFactory.createContext(
                loadedSettings, conversation,
                workspaceBindingIsCurrent = {
                    val current = session.committed.value
                    settingsStore.settingsFlow.value.getAssistantOf(current).workspaceId == boundWorkspace &&
                        (!conversation.workspaceHostAccess || current.workspaceHostAccess)
                },
                currentHandoff = {
                    val latest = session.committed.value
                    val sameWorkspace = boundWorkspace != null &&
                        settingsStore.settingsFlow.value.getAssistantOf(latest).workspaceId == boundWorkspace
                    latest.conversationHandoff(
                        regenerateNodeId, session.replyMessageId.value,
                        includeCwd = sameWorkspace && (!conversation.workspaceHostAccess || latest.workspaceHostAccess),
                        excludedAtStart = conversation.contextState.excludedMessages,
                    )
                },
                liveDelegation = if (debugRequestId != null) null else {
                    { settingsStore.settingsFlow.value to session.committed.value }
                },
            ) {
                ContextHistory.recall(session.committed.value, regenerateNodeId, session.replyMessageId.value)
            }
            val maintenance = SessionContext(
                session, turn, requestFactory, context.getString(R.string.chat_page_compressing),
                onPrepared = { step, budget, history ->
                    if (diagnostics.isTracked(conversationId)) {
                        val source = turn.assistant.systemPromptSource(
                            conversation.customSystemPrompt, conversation.config?.projectPrompt,
                        )
                        val expanded = turn.compiler?.prompt?.takeIf { it.isNotBlank() && it != source }
                        diagnostics.publishShape(conversationId, step.debugShape(turnToken, budget, history, expanded))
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
            val senderName = if (turn.assistant.useAssistantAvatar) {
                turn.assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
            } else {
                turn.model.displayName
            }
            warnIfToolsUnavailable(turn, conversationId)
            val excludedTools = if (debugRequestId == null) emptySet() else allDebugTools
            val backend = LocalModelBackendAdapter(Dispatchers.IO + session.subagents) { history ->
                requestFactory.createAgent(
                    turn = turn,
                    messages = history,
                    processingStatus = session.processingStatus,
                    takePendingParts = session.inbox::takeNotices,
                    excludedToolNames = excludedTools,
                    prepareContext = maintenance::prepare,
                )
            }
            PreparedTurn(
                backend = backend,
                senderName = senderName,
                onDurableStep = maintenance::onDurableStep,
                onCompleted = { committed ->
                    postTurnCoordinator.onTurnCompleted(conversationId, turn.assistant.enableMemory, committed)
                },
            )
        }
    }

    // 模型不支持工具调用时，搜索和 MCP 工具都不会生效，提醒一下
    private fun warnIfToolsUnavailable(turn: ChatTurnContext, conversationId: Uuid) {
        if (ModelAbility.TOOL in turn.model.abilities) return
        if (shouldUseExternalWebSearch(turn.assistant, turn.model) ||
            mcpManager.getAllAvailableTools(turn.assistant).isNotEmpty()
        ) {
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

    private suspend fun finishInterruptedPendingTools(session: ConversationSession) {
        session.tryUpdate { it.cancelInterruptedTools() }
        session.flush()
    }
}

/** The diagnostic audit marker changes only metadata. Queued and immediate sends share this path. */
internal fun QueuedMessage.asUserMessage() = UIMessage(
    role = MessageRole.USER,
    parts = parts.markDebugSource(debugRequestId),
)
