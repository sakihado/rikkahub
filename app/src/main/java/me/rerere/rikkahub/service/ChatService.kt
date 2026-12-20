package me.rerere.rikkahub.service

import android.app.Application
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.net.toUri
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ContextCheckpointInfo
import me.rerere.ai.ui.prepareForResume
import me.rerere.ai.ui.canContinueFromBreakpoint
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.model.recoverInterruptedTurn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentProgress
import me.rerere.ai.agent.RetryAttempt
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.ai.ui.activeContext
import me.rerere.ai.util.AutoTrimPlan
import me.rerere.ai.util.inspectHistoryTrim
import me.rerere.ai.util.planAutoTrim
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.ConversationMetaGenerator
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.applyAutoTrim
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.cancelInterruptedTools
import me.rerere.rikkahub.data.model.deleteMessage
import me.rerere.rikkahub.data.model.editMessage
import me.rerere.rikkahub.data.model.fillModelSnapshots
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.getStoredAssistantOf
import me.rerere.rikkahub.data.model.hasRestorableAttachments
import me.rerere.rikkahub.data.model.hasTrimmableHistory
import me.rerere.rikkahub.data.model.insertContextCheckpoint
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.lastContextTokens
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.omitAttachments
import me.rerere.rikkahub.data.model.replaceUserRegexes
import me.rerere.rikkahub.data.model.restoreAttachment
import me.rerere.rikkahub.data.model.restoreTrimmedHistory
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.data.model.selectTrimHistoryCandidates
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.trimHistoryOutputs
import me.rerere.rikkahub.data.model.updateMessageById
import me.rerere.rikkahub.data.model.withAssistantUpdate
import me.rerere.rikkahub.data.model.withGoogleThoughtSignaturesIgnored
import me.rerere.rikkahub.data.model.withNodeFavorite
import me.rerere.rikkahub.data.model.withInterruptedTools
import me.rerere.rikkahub.data.model.withToolApproval
import me.rerere.rikkahub.data.model.withTranslation
import me.rerere.rikkahub.data.model.withoutConversationFields
import me.rerere.rikkahub.data.model.withoutUnresumableToolCalls
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.hostshell.HostPrivilegeManager
import me.rerere.rikkahub.hostshell.ShellApprovalStore
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import kotlin.uuid.Uuid

private const val TAG = "ChatService"
private const val AUTO_COMPRESSION_KEEP_RECENT_MESSAGES = 2

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
    val resumeMessageId: Uuid? = null,
)

enum class ChatErrorSolution {
    CheckFastModelSettings,
}

class ChatService(
    private val context: Application,
    private val appScope: AppScope,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val requestFactory: ChatRequestFactory,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
    private val translationHandler: TranslationHandler,
    private val metaGenerator: ConversationMetaGenerator,
    val mcpManager: McpManager,
    private val filesManager: FilesManager,
    private val folderRepository: FolderRepository,
    private val backgroundShellManager: BackgroundShellManager,
    // [FORK-MERGE-POLICY: DRAFTS & HOST-SHELL] Keep ChatDraftManager + HostShell deps; omit upstream ChatDraftStore.
    private val chatDraftManager: ChatDraftManager,
    private val hostPrivilegeManager: HostPrivilegeManager? = null,
    private val shellApprovalStore: ShellApprovalStore? = null,
    private val diagnostics: ChatDiagnostics,
) {
    /** 一次 agent 运行发给模型的消息，和回复要写进的节点 */
    private class ReplyTarget(val history: List<UIMessage>, val nodeId: Uuid) {
        /** 接着已有的助手消息写时是它的 id，新开回复时为空 */
        val continuedMessageId: Uuid? get() = history.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.id
    }

    private fun replyTargetOf(conversation: Conversation, regenerateNodeId: Uuid?): ReplyTarget {
        val nodes = conversation.messageNodes
        val history = if (regenerateNodeId != null) {
            val index = nodes.indexOfFirst { it.id == regenerateNodeId }
            check(index != -1) { "Message node $regenerateNodeId not found" }
            conversation.currentMessages.take(index)
        } else {
            conversation.currentMessages
        }
        val nodeId = when {
            history.lastOrNull()?.role == MessageRole.ASSISTANT -> nodes[history.lastIndex].id
            regenerateNodeId != null -> regenerateNodeId
            else -> Uuid.random()
        }
        return ReplyTarget(history, nodeId)
    }

    /** 一轮生成的结果 */
    private sealed interface TurnResult {
        data class Finished(val reason: AgentFinishReason) : TurnResult

        /** 没能完成：错误已经报告给用户，消息队列也已暂停 */
        data object Failed : TurnResult
    }

    private val conversationStore = object : ConversationStore {
        override suspend fun prepareWrite(): (Conversation) -> Conversation {
            // 会话落库即视为开始，此时把助手的配置固定到会话上
            val settings = settingsStore.awaitLoaded()
            return { it.bindConfig(settings).fillModelSnapshots(settings) }
        }

        override suspend fun write(previous: Conversation?, current: Conversation) {
            if (previous == null && !conversationRepo.existsConversationById(current.id)) {
                conversationRepo.insertConversation(current)
            } else {
                conversationRepo.updateConversation(current)
            }
            if (previous != null && previous.messageNodes !== current.messageNodes) {
                withContext(Dispatchers.IO) { deleteUnreferencedFiles(previous, current) }
                val currentNodeIds = current.messageNodes.mapTo(HashSet()) { it.id }
                val removedNodeIds = previous.messageNodes.map { it.id }.filterNot { it in currentNodeIds }
                if (removedNodeIds.isNotEmpty()) conversationRepo.deleteNodeFavorites(current.id, removedNodeIds)
            }
        }
    }

    private val sessionManager = ConversationSessionManager(
        scope = appScope,
        store = conversationStore,
        createInitialConversation = { id ->
            Conversation.ofId(id, assistantId = settingsStore.settingsFlow.value.getCurrentAssistant().id)
        },
        onGenerationFinished = ::onSessionGenerationFinished,
        onSessionRemoved = memoryConsolidationScheduler::onConversationLeft,
    )

    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
        resumeMessageId: Uuid? = null,
    ) {
        if (error is CancellationException) return
        _errors.update {
            it + ChatError(title = title, error = error, conversationId = conversationId, solution = solution, resumeMessageId = resumeMessageId)
        }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    fun clearAllErrors() {
        _errors.value = emptyList()
    }

    private val _generationDoneFlow = MutableSharedFlow<Uuid>()
    val generationDoneFlow: SharedFlow<Uuid> = _generationDoneFlow.asSharedFlow()

    fun cleanup() = runCatching { sessionManager.cleanup() }

    init {
        chatDraftManager.setOrphanAttachmentHandler(::cleanupUnreferencedAttachmentUrls)
        appScope.launch {
            backgroundShellManager.noticeEvents.collect { event ->
                when (event) {
                    is BackgroundShellNoticeEvent.Posted -> postNotice(event.conversationId, event.key, event.notice)
                    is BackgroundShellNoticeEvent.Withdrawn ->
                        sessionManager.get(event.conversationId)?.inbox?.withdraw(event.key)
                }
            }
        }
    }

    private fun onSessionGenerationFinished(session: ConversationSession, cause: Throwable?) {
        val failed = cause != null && cause !is CancellationException
        refreshDiagnostics(session, phase = if (failed) "error" else null)
        if (failed) {
            diagnostics.record(session.id, phase = "error", kind = "job_finished", error = cause)
        }
        // 取消只来自停止（已自行暂停）或删除，这里再暂停会盖掉停止后用户发送时恢复的队列
        if (cause != null && cause !is CancellationException) session.inbox.pause()
        if (session.state.value.isAwaitingToolApproval) {
            session.inbox.failReplyWaiters(context.getString(R.string.chat_page_voice_tool_approval))
        }
        appScope.launch {
            // 先压缩再处理收件箱：压缩任务结束时会再回到这里
            if (cause == null && launchAutoCompressIfNeeded(session) != null) return@launch
            dispatchInbox(session.id)
        }
    }

    // 保留 UI/Web 的入口，生命周期和状态查询统一交给 SessionManager。
    fun addConversationReference(conversationId: Uuid) {
        sessionManager.acquire(conversationId)
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessionManager.release(conversationId)
    }

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> =
        sessionManager.getConversationFlow(conversationId)

    /** 会话的最新内容：已加载的以内存为准，否则读数据库 */
    suspend fun getConversation(conversationId: Uuid): Conversation? =
        sessionManager.get(conversationId)?.takeIf { it.isInitialized }?.state?.value
            ?: conversationRepo.getConversationById(conversationId)

    suspend fun authorizeDiagnostics(observerId: Uuid, targetId: Uuid): String? {
        if (observerId == targetId) return null
        return sessionManager.withSession(targetId) { target ->
            ensureInitialized(target)
            if (!target.existsInDatabase) return@withSession null
            diagnostics.authorizeWithHistory(observerId, targetId, buildDiagnosticSnapshot(target))
        }
    }

    internal val debugLeases = diagnostics.leases

    init {
        // No permanent session references: loading a chat for observation must not pin its history.
        appScope.launch(Dispatchers.Default) {
            debugLeases.collectLatest { active ->
                if (active.isEmpty()) return@collectLatest
                kotlinx.coroutines.coroutineScope {
                    launch {
                        val until = active.values.minOf { it.deadline }
                        kotlinx.coroutines.delay((until - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1L))
                        diagnostics.expireLeases()
                    }
                    settingsStore.settingsFlow.collect { settings ->
                        for (id in active.keys.map { it.second }.distinct()) {
                            val scope = try {
                                getConversation(id)?.debugScopeKey(settings)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                            diagnostics.validateScope(id, scope.orEmpty())
                        }
                    }
                }
            }
        }
    }

    internal suspend fun prepareDebugGrant(observer: Uuid, target: Uuid): DebugGrantTarget? {
        if (!diagnostics.isAuthorized(observer, target)) return null
        return withLoadedSession(target, createIfMissing = false) { session ->
            val settings = settingsStore.awaitLoaded()
            val chat = session.state.value
            if (settings.getChatModelOf(chat) == null) return@withLoadedSession null
            refreshDiagnostics(session)
            val snapshot = diagnosticTargets(observer).firstOrNull { it.conversationId == target }
                ?: return@withLoadedSession null
            DebugGrantTarget(snapshot, chat.debugScopeKey(settings))
        }
    }

    internal suspend fun startContinuous(observer: Uuid, confirmed: DebugGrantTarget, options: DebugGrantOptions): Boolean {
        val latest = prepareDebugGrant(observer, confirmed.snapshot.conversationId) ?: return false
        if (confirmed.scopeKey != latest.scopeKey || confirmed.snapshot.shortId != latest.snapshot.shortId) return false
        return diagnostics.startContinuous(observer, confirmed, options)
    }

    internal fun stopContinuous(observer: Uuid, target: Uuid) = diagnostics.stopContinuous(observer, target)

    fun revokeDiagnostics(observerId: Uuid, targetId: Uuid) {
        diagnostics.revoke(observerId, targetId)
    }

    fun isDiagnosticsAuthorized(observerId: Uuid, targetId: Uuid): Boolean =
        diagnostics.isAuthorized(observerId, targetId)

    fun diagnosticTargets(observerId: Uuid): List<DebugTargetSnapshot> =
        diagnostics.snapshotsFor(observerId)

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> =
        sessionManager.getGenerationJobStateFlow(conversationId)

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> =
        sessionManager.getProcessingStatusFlow(conversationId)

    fun getReplyMessageIdFlow(conversationId: Uuid): StateFlow<Uuid?> =
        sessionManager.getReplyMessageIdFlow(conversationId)

    fun getGenerationStartedAtFlow(conversationId: Uuid): StateFlow<Long?> =
        sessionManager.getGenerationStartedAtFlow(conversationId)

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> = sessionManager.getConversationJobs()

    /** 任务槽里的任务在做什么，槽空着时是 null */
    fun getActivityFlow(conversationId: Uuid): Flow<SessionActivity?> =
        sessionManager.getActivityFlow(conversationId)

    private fun buildDiagnosticSnapshot(session: ConversationSession, phase: String? = null): DebugTargetSnapshot {
        val conversation = session.state.value
        val settings = settingsStore.settingsFlow.value
        val model = settings.getChatModelOf(conversation)
        val effectivePhase = phase ?: when {
            session.isGenerating -> "running"
            conversation.isAwaitingToolApproval -> "awaiting_approval"
            session.inbox.state.value.paused -> "paused"
            session.inbox.state.value.items.isNotEmpty() -> "queued"
            else -> "idle"
        }
        return DebugTargetSnapshot(
            conversationId = session.id,
            shortId = "",
            title = conversation.title,
            runtimeVersion = BuildConfig.VERSION_NAME,
            model = model?.displayName ?: "unknown",
            workspace = conversation.workspaceCwd,
            phase = effectivePhase,
            task = if (session.processingStatus.value != null) "processing" else null,
            queueSize = session.inbox.state.value.items.size + if (session.submittingMessage != null) 1 else 0,
            awaitingApproval = conversation.isAwaitingToolApproval,
            lastPersistedAt = session.lastFlushedAt,
        )
    }

    private fun refreshDiagnostics(session: ConversationSession, phase: String? = null) {
        if (!diagnostics.isTracked(session.id)) return
        if (debugLeases.value.keys.any { it.second == session.id }) {
            val scope = runCatching { session.state.value.debugScopeKey(settingsStore.settingsFlow.value) }.getOrNull()
            diagnostics.validateScope(session.id, scope.orEmpty())
        }
        diagnostics.updateSnapshot(buildDiagnosticSnapshot(session, phase))
    }

    /** 会话是否已开始（已落库、正在生成或已有待发消息），用于区分正式会话草稿与空白新对话草稿 */
    fun isConversationStarted(conversationId: Uuid): Boolean {
        val session = sessionManager.get(conversationId) ?: return false
        return session.existsInDatabase ||
            session.isGenerating ||
            session.submittingMessage != null ||
            session.inbox.state.value.messages.isNotEmpty()
    }

    private fun launchGenerationJob(
        conversationId: Uuid,
        keepAliveInBackground: Boolean = true,
        activity: SessionActivity = SessionActivity.Generating,
        block: suspend () -> Unit,
    ): Job {
        if (!keepAliveInBackground) return appScope.launch(start = CoroutineStart.LAZY) { block() }

        return appScope.launch(start = CoroutineStart.LAZY) {
            val generationId = Uuid.random()
            val foregroundStarted = ChatGenerationForegroundService.acquire(
                context = context,
                generationId = generationId,
                conversationId = conversationId,
                activity = activity,
            )
            try {
                block()
            } finally {
                if (foregroundStarted) {
                    ChatGenerationForegroundService.release(context, generationId)
                }
            }
        }
    }

    // ---- 初始化对话 ----

    /** 会话是否已经落库；内存里没有这个会话时按已落库处理 */
    fun isConversationPersisted(conversationId: Uuid): Boolean =
        sessionManager.snapshot().firstOrNull { it.id == conversationId }?.existsInDatabase ?: true

    /**
     * 加载会话并把当前助手切成会话所属的助手。
     * 会话还不存在时用 [assistantId] 新建（为空则用当前助手）：显式传入，避免其他会话初始化时并发改了当前助手。
     */
    suspend fun initializeConversation(conversationId: Uuid, assistantId: Uuid? = null) {
        withLoadedSession(conversationId, newConversationAssistantId = assistantId) { session ->
            settingsStore.selectAssistant(session.state.value.assistantId)
        }
    }

    private suspend fun ensureInitialized(session: ConversationSession) {
        session.initialize(
            load = { loadConversation(session.id) },
            create = { newConversation(session.id) },
        )
    }

    /** 持有会话引用并确保已加载后执行 [block]；[createIfMissing] 为 false 时数据库里没有就抛 NotFoundException */
    private suspend fun <T> withLoadedSession(
        conversationId: Uuid,
        createIfMissing: Boolean = true,
        newConversationAssistantId: Uuid? = null,
        block: suspend (ConversationSession) -> T,
    ): T = sessionManager.withSession(conversationId) { session ->
        session.initialize(
            load = { loadConversation(conversationId) },
            create = {
                if (!createIfMissing) throw NotFoundException("Conversation not found")
                newConversation(conversationId, newConversationAssistantId)
            },
        )
        block(session).also { if (!session.isGenerating) refreshDiagnostics(session) }
    }

    // 带上助手的预设消息；[assistantId] 为空或助手已被删除时用当前助手
    private suspend fun newConversation(conversationId: Uuid, assistantId: Uuid? = null): Conversation {
        val settings = settingsStore.awaitLoaded()
        val assistant = assistantId?.let { settings.getAssistantById(it) } ?: settings.getCurrentAssistant()
        return Conversation.ofId(
            id = conversationId,
            assistantId = assistant.id,
            newConversation = true
        ).updateCurrentMessages(assistant.presetMessages)
    }

    // 引入会话配置之前创建的会话没有固定配置，加载时按助手当前的值补上，之后不再随助手变化。
    private suspend fun loadConversation(conversationId: Uuid): Conversation? {
        val conversation = conversationRepo.getConversationById(conversationId) ?: return null
        // settingsFlow 在启动初期还是占位值，固定配置必须基于真实设置
        val bound = conversation.bindConfig(settingsStore.awaitLoaded())
        if (bound !== conversation) conversationRepo.updateConversationConfig(bound)
        val recovered = bound.recoverInterruptedTurn()
        if (recovered !== bound) conversationRepo.updateConversation(recovered)
        return recovered
    }

    /**
     * 加载会话后在最新状态上修改并落库。
     * 删除消息或切换分支也可能解除工具审批阻塞，落库后重新检查队列。
     */
    private suspend fun mutate(conversationId: Uuid, transform: (Conversation) -> Conversation): Conversation =
        withLoadedSession(conversationId) { session ->
            session.update(transform)
            session.flush().also { dispatchInbox(conversationId) }
        }

    // 只删上次落库时引用、这次落库不再引用的文件；只在内存里出现过的文件宁可漏删也不误删
    private fun deleteUnreferencedFiles(previous: Conversation, current: Conversation) {
        val session = sessionManager.get(current.id)
        val queuedFiles = (session?.inbox?.state?.value?.messages.orEmpty() +
            listOfNotNull(session?.submittingMessage))
            .flatMap { it.parts }.localFileUrls().map { it.toUri() }
        val draftFiles = chatDraftManager.allReferencedLocalFileUrls().map { it.toUri() }
        val retainedFiles = (current.files + queuedFiles + draftFiles).toSet()
        val deletedFiles = previous.files.filter { it !in retainedFiles }
        if (deletedFiles.isNotEmpty()) {
            filesManager.deleteChatFiles(deletedFiles)
            Log.w(TAG, "deleteUnreferencedFiles: $deletedFiles")
        }
    }

    // ---- 发送消息 ----

    fun getInboxFlow(conversationId: Uuid): StateFlow<InboxState> =
        sessionManager.getInboxFlow(conversationId)

    /** 删除收件箱里的一项：用户输入连同只被它引用的附件一起删，通知直接丢弃 */
    fun removeInboxItem(conversationId: Uuid, itemId: Uuid) {
        (sessionManager.get(conversationId)?.inbox?.remove(itemId) as? QueuedMessage)
            ?.let(::cleanupQueuedAttachments)
        dispatchInbox(conversationId)
    }

    fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage? =
        sessionManager.get(conversationId)?.inbox?.beginEdit(messageId)

    fun finishEditQueuedMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>? = null
    ) {
        sessionManager.get(conversationId)?.inbox?.finishEdit(messageId, parts)
            ?.let(::cleanupQueuedAttachments)
        dispatchInbox(conversationId)
    }

    private fun cleanupQueuedAttachments(previous: QueuedMessage) {
        cleanupUnreferencedAttachmentUrls(previous.parts.localFileUrls())
    }

    private fun cleanupUnreferencedAttachmentUrls(candidates: Set<String>) {
        if (candidates.isEmpty()) return
        appScope.launch(Dispatchers.IO) {
            try {
                // 未打开的会话及未选中的分支也可能引用同一附件。
                val persistedReferences =
                    candidates.filter { conversationRepo.hasFileReference(it) }.toSet()
                // 数据库查询挂起期间队列或草稿可能已变化，删除前重新读取内存引用。
                val currentSessions = sessionManager.snapshot()
                val sessionReferences = currentSessions.flatMap { session ->
                    session.state.value.messageNodes.flatMap { node ->
                        node.messages.flatMap { it.parts }
                    } + session.inbox.state.value.messages.flatMap { it.parts } +
                        listOfNotNull(session.submittingMessage).flatMap { it.parts }
                }.localFileUrls()
                val draftReferences = chatDraftManager.allReferencedLocalFileUrls()
                val unusedFiles = candidates - persistedReferences - sessionReferences - draftReferences
                if (unusedFiles.isNotEmpty()) {
                    filesManager.deleteChatFiles(unusedFiles.map { it.toUri() })
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // 无法确认引用时保留文件，避免误删。
                Log.w(TAG, "Failed to clean unreferenced attachments", e)
            }
        }
    }

    fun resumeInbox(conversationId: Uuid) {
        sessionManager.get(conversationId)?.inbox?.resume()
        dispatchInbox(conversationId)
    }

    fun sendMessage(conversationId: Uuid, content: List<UIMessagePart>, answer: Boolean = true) {
        if (content.isEmptyInputMessage()) return
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            // 没有排队的用户输入时，新消息就是用户要继续的意思；等待中的通知跟着这一轮发出
            if (session.inbox.state.value.messages.isEmpty()) session.inbox.resume()
            session.inbox.enqueue(content, answer)
            dispatchInbox(conversationId)
        }
    }

    /** Enqueue immediately; the result belongs to this item even after edits or later turns. */
    fun enqueueVoiceMessage(conversationId: Uuid, text: String): Deferred<String?> {
        val session = sessionManager.getOrCreate(conversationId)
        val reply = CompletableDeferred<String?>()
        synchronized(session) {
            check(text.isNotBlank()) { context.getString(R.string.chat_page_voice_empty) }
            check(!session.inbox.state.value.paused || session.inbox.state.value.messages.isEmpty()) {
                context.getString(R.string.chat_page_voice_resume_queue)
            }
            check(!session.state.value.isAwaitingToolApproval) {
                context.getString(R.string.chat_page_voice_tools_before_resume)
            }
            if (session.inbox.state.value.messages.isEmpty()) session.inbox.resume()
            session.inbox.enqueue(listOf(UIMessagePart.Text(text)), reply = reply)
            dispatchInbox(conversationId)
        }
        return reply
    }

    /**
     * 放入一条运行时通知，例如后台命令结束。
     * 正在生成时这一轮在下一步请求模型前取走；空闲时主动开一轮，不用等用户再发消息。
     */
    fun postNotice(conversationId: Uuid, key: String, notice: UIMessagePart.Notice) {
        sessionManager.getOrCreate(conversationId).inbox.post(key, notice)
        dispatchInbox(conversationId)
    }

    /** 会话空闲时从收件箱开始下一轮：先发用户输入，只剩通知时单独开一轮 */
    private fun dispatchInbox(conversationId: Uuid): Job? {
        val session = sessionManager.get(conversationId) ?: return null
        synchronized(session) {
            if (!session.canStartNextTurn) return null
            return when (val next = session.inbox.takeNext() ?: return null) {
                is InboxTurn.Message -> {
                    session.submittingMessage = next.message
                    sendQueuedMessage(session, next.message)
                }

                InboxTurn.Notices -> sendQueuedNotices(session)
            }
        }
    }

    private fun sendQueuedMessage(session: ConversationSession, queued: QueuedMessage): Job {
        val conversationId = session.id
        diagnostics.record(
            targetId = conversationId,
            phase = "accepted",
            kind = "received",
            requestId = queued.debugRequestId,
        )
        refreshDiagnostics(session, phase = "accepted")
        // 新消息开始初始化前就清掉旧回复，初始化失败或任务启动前取消也不能留下旧预览。
        session.replyMessageId.value = null
        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = queued.answer,
        ) {
            try {
                ensureInitialized(session)
                finishInterruptedPendingTools(session)

                val assistant = settingsStore.awaitLoaded().getStoredAssistantOf(session.state.value)
                // Debug input is already transformed, displayed and revalidated. Never apply a regex twice.
                val processedContent = if (queued.debugRequestId != null) queued.parts else queued.parts.replaceUserRegexes(assistant)

                val previousIds = session.state.value.currentMessages.mapTo(HashSet()) { it.id }
                // 等待中的通知存成用户消息之前的节点：写进回复的话，重新生成时就丢了。
                // 不回复时留在收件箱，这一轮结束后单独开一轮
                val notices = if (queued.answer && queued.debugRequestId == null) session.inbox.takeNotices() else emptyList()
                session.update {
                    it.copy(
                        messageNodes = it.messageNodes +
                            listOfNotNull(notices.takeIf { n -> n.isNotEmpty() }?.toNoticeNode()) +
                            UIMessage(
                                role = MessageRole.USER,
                                parts = processedContent,
                            ).toMessageNode(),
                    )
                }
                session.flush()
                diagnostics.record(
                    targetId = conversationId,
                    phase = "initial_flush_ok",
                    kind = "persisted",
                    requestId = queued.debugRequestId,
                )
                refreshDiagnostics(session, phase = "state_created")
                session.submittingMessage = null

                val result = if (queued.answer) runTurn(session, debugRequestId = queued.debugRequestId) else null

                queued.reply?.completeWith(runCatching {
                    check(result != TurnResult.Failed) { context.getString(R.string.chat_page_voice_generation_failed) }
                    check((result as? TurnResult.Finished)?.reason !is AgentFinishReason.AwaitingApproval) {
                        context.getString(R.string.chat_page_voice_tool_approval)
                    }
                    session.state.value.currentMessages
                        .filter { it.id !in previousIds && it.role == MessageRole.ASSISTANT }
                        .joinToString("\n") { it.toText() }
                })
                // Voice owns playback, including when its observer has already left the page.
                // The ordinary autoplay collector must not read a late voice reply again.
                if (queued.reply == null) _generationDoneFlow.emit(conversationId)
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
                refreshDiagnostics(session, phase = "error")
                queued.reply?.completeExceptionally(e)
                e.printStackTrace()
                reportFailure(session, e, R.string.error_title_send_message)
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                queued.reply?.completeExceptionally(cause)
                diagnostics.progress(queued.debugRequestId, "job_ended", if (cause is CancellationException) DebugExecution.CANCELLED else DebugExecution.FAILED, error = cause)
            }
            synchronized(session) {
                if (session.submittingMessage?.id == queued.id) session.submittingMessage = null
            }
        }
        session.setJob(job)
        return job
    }

    /** 只有通知在等时开的一轮：通知存成一个 user 节点，模型的回复是它的下一个节点 */
    private fun sendQueuedNotices(session: ConversationSession): Job {
        val conversationId = session.id
        session.replyMessageId.value = null
        val job = launchGenerationJob(conversationId = conversationId) {
            try {
                // 通知来自已经开始过的会话；会话刚被删除时不能重新创建
                session.initialize(
                    load = { loadConversation(conversationId) },
                    create = { throw NotFoundException("Conversation not found") },
                )
                // 加载前不知道是否在等审批；审批后执行完工具，这一轮会自己取走通知
                if (session.state.value.isAwaitingToolApproval) return@launchGenerationJob
                val notices = session.inbox.takeNotices()
                if (notices.isEmpty()) return@launchGenerationJob
                // 存成 user 节点：重新生成和分支都和普通消息一样
                session.update { it.copy(messageNodes = it.messageNodes + notices.toNoticeNode()) }
                session.flush()
                runTurn(session)
                _generationDoneFlow.emit(conversationId)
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
    private fun reportFailure(session: ConversationSession, error: Exception, @StringRes title: Int) {
        if (error is CancellationException) throw error
        session.inbox.pause()
        addError(error, session.id, title = context.getString(title))
    }

    // ---- 重新生成消息 ----

    /** 重新生成用户消息时去掉它之后的节点再回复；重新生成助手消息时在它的节点上新开一个分支 */
    fun regenerateAtMessage(conversationId: Uuid, messageId: Uuid) {
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            val previousJob = session.getJob()
            val job = launchGenerationJob(conversationId = conversationId) {
                try {
                    previousJob?.join()
                    session.replyMessageId.value = null
                    ensureInitialized(session)
                    val node = session.state.value.getMessageNodeByMessageId(messageId)
                        ?: return@launchGenerationJob

                    if (node.role == MessageRole.USER) {
                        session.tryUpdate { conversation ->
                            val index = conversation.messageNodes.indexOfFirst { it.id == node.id }
                            // 查找之后这条消息被删掉了
                            if (index == -1) return@tryUpdate null
                            conversation.copy(messageNodes = conversation.messageNodes.take(index + 1))
                        } ?: return@launchGenerationJob
                        session.flush()
                        runTurn(session)
                    } else {
                        runTurn(session, regenerateNodeId = node.id)
                    }

                    _generationDoneFlow.emit(conversationId)
                } catch (e: Exception) {
                    reportFailure(session, e, R.string.error_title_regenerate_message)
                }
            }

            session.setJob(job)
        }
    }

    fun continueFromBreakpoint(conversationId: Uuid, messageId: Uuid) {
        val session = sessionManager.get(conversationId) ?: return
        session.startBreakpointJob(messageId) { target ->
            launchGenerationJob(conversationId) {
                try {
                    val updated = session.tryUpdate { conversation ->
                        val node = conversation.messageNodes.lastOrNull() ?: return@tryUpdate null
                        if (node.currentMessage != target) return@tryUpdate null
                        val prepared = target.prepareForResume() ?: return@tryUpdate null
                        conversation.upsertMessage(node.id, prepared)
                    } ?: return@launchGenerationJob
                    session.flush()
                    _errors.update { errors -> errors.filterNot { it.conversationId == conversationId && it.resumeMessageId == messageId } }
                    if (!updated.isAwaitingToolApproval) {
                        runTurn(session, resumeMessageId = messageId)
                        _generationDoneFlow.emit(conversationId)
                    }
                } catch (e: Exception) {
                    // Preparation/persistence can fail before runTurn owns the message.
                    session.update { conversation -> conversation.updateMessageById(messageId) { message ->
                        if (message.stopReason == AssistantStopReason.RUNNING) message.copy(stopReason =
                            if (e is CancellationException) AssistantStopReason.CANCELLED else AssistantStopReason.ERROR) else message
                    } }
                    reportFailure(session, e, R.string.error_title_generation)
                }
            }
        }
    }

    private suspend fun registerDebugProposals(
        observerId: Uuid,
        message: UIMessage,
        existingCalls: Set<String>,
    ): UIMessage {
        var changed = false
        val parts = message.parts.map { part ->
            if (part !is UIMessagePart.Tool || !part.isNewDebugCard(existingCalls)) {
                part
            } else {
                val args = part.inputAsJson().jsonObject
                val target = args["target"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val text = args["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val reason = args["reason"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val shareReply = args["share_reply"]?.jsonPrimitive?.booleanOrNull == true
                val proposal = try {
                    // The short ID resolves authority, not the contents of the approval.
                    val selected = requireNotNull(diagnostics.snapshotFor(observerId, target))
                    withLoadedSession(selected.conversationId, createIfMissing = false) { session ->
                        val current = session.state.value
                        val settings = settingsStore.awaitLoaded()
                        val input = settings.getStoredAssistantOf(current).debugInput(text)
                        val scope = current.debugScopeKey(settings)
                        val version = current.debugApprovalKey(settings.getChatModelOf(current), input, scope)
                        refreshDiagnostics(session)
                        diagnostics.ensureProposal(observerId, part.toolCallId, target, input, reason, shareReply, version, text, scope)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                val metadata = buildJsonObject {
                    put("debug_request_id", proposal?.requestId ?: "")
                    put("debug_target", target)
                    put("debug_target_title", proposal?.targetSnapshot?.title ?: "unknown")
                    put("debug_model", proposal?.targetSnapshot?.model ?: "unknown")
                    put("debug_workspace", proposal?.targetSnapshot?.workspace ?: "none")
                    put("debug_reason", reason)
                    if (proposal != null && proposal.text != text) put("debug_input", proposal.text)
                    put("debug_share_reply", shareReply)
                    put("debug_continuous", proposal?.leaseId != null)
                    if (proposal == null) put("debug_proposal_error", "invalid_or_expired")
                }
                changed = true
                part.copy(metadata = metadata)
            }
        }
        return if (changed) message.copy(parts = parts) else message
    }

    private fun debugAck(
        requestId: String?,
        status: DebugRequestStatus,
        message: String,
    ): String = buildJsonObject {
        put("requestId", requestId ?: "unknown")
        put("status", status.name.lowercase())
        put("message", message)
    }.toString()

    private fun Conversation.withDebugAnswer(toolCallId: String, answer: String): Conversation? {
        val target = currentMessages.lastOrNull { message ->
            message.getTools().any { it.toolCallId == toolCallId && it.approvalState is ToolApprovalState.Answered }
        } ?: return null
        return updateMessageById(target.id) { message ->
            message.copy(parts = message.parts.map { part ->
                if (part is UIMessagePart.Tool && part.toolCallId == toolCallId) {
                    part.copy(approvalState = ToolApprovalState.Answered(answer))
                } else part
            })
        }
    }

    private suspend fun dispatchDebugRequest(
        proposal: DebugSendProposal,
        options: DebugGrantOptions?,
    ): DebugDispatchResult {
        val targetId = proposal.targetId ?: return DebugDispatchResult.Rejected(
            DebugRequestStatus.UNKNOWN,
            "Target is not authorized or no longer exists",
        )
        if (!conversationRepo.existsConversationById(targetId)) {
            return DebugDispatchResult.Rejected(DebugRequestStatus.UNKNOWN, "Target conversation no longer exists")
        }
        val settings = settingsStore.awaitLoaded()
        return sessionManager.withSession(targetId) { target ->
            ensureInitialized(target)
            val current = target.state.value
            val isBusy = target.isGenerating || target.submittingMessage != null ||
                target.inbox.state.value.items.isNotEmpty() || current.isAwaitingToolApproval || target.inbox.state.value.paused
            val model = settings.getChatModelOf(current)
            val scope = current.debugScopeKey(settings)
            diagnostics.validateScope(targetId, scope)
            val version = if (isBusy) null else withContext(Dispatchers.Default) {
                val input = settings.getStoredAssistantOf(current).debugInput(proposal.originalText)
                current.debugApprovalKey(model, input, scope)
            }
            synchronized(target) {
                var permitted = true
                val result = dispatchApprovedDebugRequest(
                    proposal = proposal,
                    actualTargetId = target.state.value.id,
                    authorized = diagnostics.isAuthorized(proposal.observerId, target.id) &&
                        diagnostics.request(proposal.requestId)?.status == DebugRequestStatus.CONSUMED,
                    persisted = target.existsInDatabase,
                    modelAvailable = settings.getChatModelOf(target.state.value) != null,
                    busy = isBusy || target.isGenerating || target.submittingMessage != null ||
                        target.inbox.state.value.items.isNotEmpty() ||
                        target.state.value.isAwaitingToolApproval || target.inbox.state.value.paused,
                    currentVersion = version.takeIf {
                        val latest = settingsStore.settingsFlow.value
                        target.state.value === current && (latest === settings || current.debugScopeKey(latest) == scope)
                    },
                ) {
                    permitted = diagnostics.schedule(proposal, scope, options) {
                        sendQueuedMessage(
                            target,
                            QueuedMessage(
                                parts = listOf(
                                    UIMessagePart.Text(
                                        proposal.text,
                                        metadata = buildJsonObject {
                                            put("source", "debug_send")
                                            put("request_id", proposal.requestId)
                                        },
                                    )
                                ),
                                debugRequestId = proposal.requestId,
                            ),
                        )
                        diagnostics.updateRequest(
                            requestId = proposal.requestId,
                            status = DebugRequestStatus.ACCEPTED,
                            targetRequestId = proposal.requestId,
                        )
                    }
                }
                if (permitted) result else DebugDispatchResult.Rejected(
                    DebugRequestStatus.DENIED, "Expired, revoked, changed or over limit; no input sent. Do not retry automatically.",
                )
            }
        }
    }

    fun handleDebugSendCardShown(observerId: Uuid, toolCallId: String) {
        diagnostics.markShown(observerId, toolCallId)
    }

    /** Only the local card and a service-validated lease may answer this tool. */
    private suspend fun resolveDebugSend(
        session: ConversationSession,
        decision: DebugCardDecision,
        automatic: Boolean,
    ): Boolean {
        val observerId = session.id
        val (callId, cardId, approved, options) = decision
        val pending = session.state.value.currentMessages.flatMap { it.getTools() }
            .singleOrNull { it.toolCallId == callId && it.isPending } ?: return false
        if (pending.toolName != DEBUG_SEND_REQUEST_TOOL_NAME ||
            pending.metadata?.get("debug_request_id")?.jsonPrimitive?.contentOrNull != cardId
        ) return false
        val proposal = cardId?.takeIf { it.isNotEmpty() }?.let {
            diagnostics.consumeProposal(observerId, callId, approved, it, automatic)
        }
        proposal?.targetId?.let { id ->
            val kind = when {
                automatic -> "continuous_approved"
                approved -> "approved"
                else -> "denied"
            }
            diagnostics.record(id, "approval", kind, requestId = proposal.requestId)
        }
        if (!approved || proposal == null) {
            val reason = if (approved) "expired; create a new request" else "rejected"
            session.tryUpdate {
                it.withToolApproval(callId, ToolApprovalState.Denied("Debug request $cardId $reason"))
            } ?: return false
            session.flush()
            return true
        }
        val id = proposal.requestId
        val consumed = debugAck(id, DebugRequestStatus.CONSUMED, "Approval consumed; dispatch result is pending")
        if (session.tryUpdate { it.withToolApproval(callId, ToolApprovalState.Answered(consumed)) } == null) {
            diagnostics.updateRequest(id, DebugRequestStatus.UNKNOWN)
            return false
        }
        // An interrupted observer must never replay an already dispatched input.
        try {
            session.flush()
        } catch (e: Exception) {
            diagnostics.updateRequest(id, DebugRequestStatus.UNKNOWN, error = e)
            throw e
        }
        val dispatch = try {
            dispatchDebugRequest(proposal, options)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnostics.updateRequest(id, DebugRequestStatus.UNKNOWN, error = e)
            DebugDispatchResult.Rejected(DebugRequestStatus.UNKNOWN, "Could not verify dispatch; do not retry automatically")
        }
        val (status, message) = when (dispatch) {
            DebugDispatchResult.Accepted -> DebugRequestStatus.ACCEPTED to
                "Accepted. Query debug_conversation with requestId and waitSeconds to check execution."
            is DebugDispatchResult.Rejected -> dispatch.status to dispatch.message
        }
        if (status != DebugRequestStatus.ACCEPTED) diagnostics.updateRequest(id, status)
        session.tryUpdate { it.withDebugAnswer(callId, debugAck(id, status, message)) } ?: return false
        session.flush()
        return true
    }

    fun handleDebugSendApproval(observerId: Uuid, decision: DebugCardDecision) {
        val session = sessionManager.getOrCreate(observerId)
        synchronized(session) {
            val previousJob = session.getJob()
            val job = launchGenerationJob(observerId) {
                try {
                    afterPreviousGeneration(previousJob) {
                        ensureInitialized(session)
                        if (!resolveDebugSend(session, decision, automatic = false)) return@afterPreviousGeneration
                        if (!session.state.value.isAwaitingToolApproval) runTurn(session)
                        _generationDoneFlow.emit(observerId)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    diagnostics.record(observerId, "error", "debug_approval", requestId = decision.requestId, error = e)
                    reportFailure(session, e, R.string.error_title_tool_approval)
                }
            }
            session.setJob(job, cancelPrevious = false)
        }
    }

    // ---- 处理工具调用审批 ----

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
    ) {
        val session = sessionManager.getOrCreate(conversationId)
        if (session.isInitialized && session.state.value.currentMessages
                .flatMap { it.getTools() }
                .any { it.toolCallId == toolCallId && it.toolName == DEBUG_SEND_REQUEST_TOOL_NAME }
        ) {
            // Neither generic nor remote tool approval may authorize cross-conversation sends.
            return
        }
        synchronized(session) {
            val previousJob = session.getJob()

            val hasOtherPendingTools = session.state.value.currentMessages.any { message ->
                message.getTools().any { it.isPending && it.toolCallId != toolCallId }
            }

            val job = launchGenerationJob(
                conversationId = conversationId,
                keepAliveInBackground = !hasOtherPendingTools,
            ) {
                try {
                    afterPreviousGeneration(previousJob) {
                        ensureInitialized(session)
                        val newApprovalState = when {
                            answer != null -> ToolApprovalState.Answered(answer)
                            approved -> ToolApprovalState.Approved
                            else -> ToolApprovalState.Denied(reason)
                        }

                        val updated = session.tryUpdate { it.withToolApproval(toolCallId, newApprovalState) }
                            ?: return@afterPreviousGeneration
                        session.flush()

                        // Only continue generation when all pending tools are handled
                        if (!updated.isAwaitingToolApproval) {
                            val replyId = updated.messageNodes.lastOrNull()?.currentMessage?.id
                            val requestId = diagnostics.continuation(conversationId, replyId)
                            diagnostics.record(conversationId, "tool_approval", if (approved) "approved" else "denied", requestId = requestId)
                            runTurn(session, debugRequestId = requestId)
                        }

                        _generationDoneFlow.emit(conversationId)
                    }
                } catch (e: Exception) {
                    reportFailure(session, e, R.string.error_title_tool_approval)
                }
            }

            session.setJob(job, cancelPrevious = false)
        }
    }

    // ---- 生成回复 ----

    /**
     * 生成一轮回复：请求模型、执行工具，直到模型不再调用工具、有工具需要审批或达到步数上限。
     *
     * 默认接着当前分支的末尾回复；[regenerateNodeId] 不为空时只发送这个节点之前的消息，回复作为它的新分支。
     * 发送的最后一条是助手消息时从它继续（比如审批之后），回复写回那条消息。
     * 开了自动压缩时，工具执行完发现上下文占用达到阈值就在这里压缩，之后的步骤写进检查点后面新的一条回复。
     * 失败时报告错误、暂停消息队列并返回 [TurnResult.Failed]；取消时直接抛出。
     */
    private suspend fun runTurn(
        session: ConversationSession,
        regenerateNodeId: Uuid? = null,
        resumeMessageId: Uuid? = null,
        debugRequestId: String? = null,
    ): TurnResult {
        val conversationId = session.id
        val turnToken = diagnostics.nextTurnToken()
        var stage = "context"
        var generatedReplyId: Uuid? = null
        diagnostics.progress(debugRequestId, stage)
        diagnostics.record(
            targetId = conversationId,
            phase = "running",
            kind = "accepted",
            turn = turnToken,
            requestId = debugRequestId,
        )
        refreshDiagnostics(session, phase = "running")
        // 先清理上一轮状态；确定历史后，仅为真正的续写恢复消息 ID。
        session.replyMessageId.value = resumeMessageId
        // 生成开始前失败时通知只用来取消 Live Update，用不到发送者名称
        var senderName = ""
        try {
            val settings = settingsStore.awaitLoaded()
            // 清掉上一轮的建议；没法继续执行的工具调用发给模型会被拒绝，先去掉。
            // 重新生成时只清理要发给模型的节点，被重新生成的节点保持原样，旧回复留作分支
            val conversation = session.update { latest ->
                val untilNode = regenerateNodeId
                    ?.let { nodeId -> latest.messageNodes.indexOfFirst { it.id == nodeId } }
                    ?.takeIf { it != -1 }
                    ?: latest.messageNodes.size
                check(resumeMessageId == null || latest.messageNodes.lastOrNull()?.currentMessage?.id == resumeMessageId) { "Resume target changed" }
                latest.copy(chatSuggestions = emptyList()).withoutUnresumableToolCalls(untilNode, resumeMessageId)
            }

            var target = replyTargetOf(conversation, regenerateNodeId)
            // 接着上一条助手消息写时就是它，否则等第一次输出。要在 createContext 之前换掉，
            // 它会挂起也可能失败，期间或失败后不能还指着上一轮的回复
            session.replyMessageId.value = target.continuedMessageId
            // 中途压缩把检查点插在回复之后；重新生成较早的消息时后面还有别的节点，不压缩
            val canCompress = regenerateNodeId == null || conversation.messageNodes.lastOrNull()?.id == regenerateNodeId

            val turn = requestFactory.createContext(settings, conversation) {
                val live = session.state.value
                // A regenerated response may only recall its own prefix, not later turns or alternatives.
                if (regenerateNodeId == null) live.currentMessages else {
                    val index = live.messageNodes.indexOfFirst { it.id == regenerateNodeId }
                    val reply = live.messageNodes.getOrNull(index)?.currentMessage
                    live.currentMessages.take(index.coerceAtLeast(0)) + listOfNotNull(
                        reply?.takeIf { it.id == session.replyMessageId.value }
                    )
                }
            }
            diagnostics.record(
                targetId = conversationId,
                phase = "state_created",
                kind = "context_ready",
                turn = turnToken,
                requestId = debugRequestId,
            )
            refreshDiagnostics(session, phase = "context_ready")
            senderName = if (turn.assistant.useAssistantAvatar) {
                turn.assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
            } else {
                turn.model.displayName
            }
            warnIfToolsUnavailable(turn, conversationId)

            var finishReason: AgentFinishReason? = null
            // 本次暂停是因为自动裁剪而不是自动压缩
            var pendingAutoTrim: AutoTrimPlan? = null
            val maintainContext = canCompress && (turn.assistant.autoTrimConfig().isEnabled || settings.enableAutoCompress)
            // Preflight only the initial user request, never a retry/continuation or the handoff itself.
            var preflightPending = maintainContext && regenerateNodeId == null && target.continuedMessageId == null
            var justCompressed = false
            try {
                while (true) {
                    if (preflightPending) {
                        preflightPending = false
                        var estimate = requestFactory.estimateContextTokens(turn, target.history)
                        val plan = planAutoTrimForStep(session, turn, estimate)
                        if (plan != null) {
                            applyAutoTrimPlan(session, plan)
                            diagnostics.record(conversationId, "context", "trimming", turnToken, debugRequestId,
                                count = plan.targets.size, bytes = plan.freedBytes)
                            target = replyTargetOf(session.state.value, regenerateNodeId = null)
                            estimate = requestFactory.estimateContextTokens(turn, target.history)
                        }
                        val keep = autoKeepCount(target.history)
                        if (keep != null && reachesAutoCompressThreshold(turn.model, estimate)) {
                            diagnostics.record(conversationId, "context", "preflight_compress", turnToken, debugRequestId,
                                count = estimate)
                            try {
                                insertCompressionCheckpoint(session, "", keep, clearSuggestions = false)
                                target = replyTargetOf(session.state.value, regenerateNodeId = null)
                                justCompressed = true
                            } catch (error: Exception) {
                                if (error is CancellationException) throw error
                                Log.w(TAG, "Preflight compression skipped", error)
                                diagnostics.record(conversationId, "context", "compression_failed", turnToken, debugRequestId,
                                    error = error)
                            }
                        }
                    }

                    val replyNodeId = target.nodeId
                    var answeredAutomatically = false
                    val (request, hooks) = requestFactory.createAgent(
                        turn = turn,
                        messages = target.history,
                        processingStatus = session.processingStatus,
                        takePendingParts = session.inbox::takeNotices,
                        allowRequestRetry = debugRequestId == null,
                        excludedToolNames = if (debugRequestId == null) emptySet() else setOf(DEBUG_SEND_REQUEST_TOOL_NAME),
                        pauseAfterTools = pause@{ message ->
                            if (!maintainContext) return@pause false
                            // Usage 来自模型请求，早于这一批工具输出；结合当前会话投影估算，
                            // 让一个刚产生的大工具结果能在下一次模型请求前就触发维护。
                            val estimatedCurrentTokens = requestFactory.estimateContextTokens(
                                turn = turn,
                                messages = session.state.value.currentMessages,
                            )
                            val currentContextTokens = maxOf(message.inputContextTokens() ?: 0, estimatedCurrentTokens)
                            // 先试本地自动裁剪：不打断这一轮回复，命中就直接停在这里
                            val plan = planAutoTrimForStep(
                                session = session,
                                turn = turn,
                                contextTokens = currentContextTokens,
                            )
                            if (plan != null) {
                                pendingAutoTrim = plan
                                return@pause true
                            }
                            // If even a fresh handoff crosses the watermark, summarizing it again will not help.
                            if (justCompressed) {
                                justCompressed = false
                                if (reachesAutoCompressThreshold(turn.model, currentContextTokens)) {
                                    session.autoCompressedReplyId = message.id
                                }
                            }
                            // 同一条回复只试一次，压缩失败后接着它写时不再重试
                            if (message.id == session.autoCompressedReplyId) return@pause false
                            if (!reachesAutoCompressThreshold(turn.model, currentContextTokens)) return@pause false
                            true
                        },
                    )
                    finishReason = null
                    // [FORK-MERGE-POLICY: CHECKPOINTS] Keep synchronous durableHooks + single runAgent collector below;
                    // drop upstream's flowOn collector & 30s saveTurnCheckpoint (never leave two runAgent loops).
                    // No buffered flowOn between a preview and a persistence barrier: by the time
                    // onCheckpoint runs, collect has applied that exact MessageUpdated to this node.
                    val durableHooks = object : me.rerere.ai.agent.AgentHooks by hooks {
                        override fun onProgress(progress: AgentProgress) {
                            if (!diagnostics.isTracked(conversationId) && debugRequestId == null) return
                            stage = progress.name.lowercase()
                            diagnostics.progress(debugRequestId, stage)
                            diagnostics.record(conversationId, "agent", stage, turnToken, debugRequestId)
                            refreshDiagnostics(session, stage)
                        }

                        override suspend fun onCheckpoint(message: UIMessage) {
                            val persisted = session.flush()
                            check(persisted.getMessageNodeByMessageId(message.id)?.currentMessage?.parts == message.parts) {
                                "Checkpoint target changed before it could be saved"
                            }
                        }
                    }
                    withContext(Dispatchers.IO) {
                        runAgent(request, durableHooks).collect { event ->
                            when (event) {
                                is AgentEvent.MessageUpdated -> {
                                    // 生成过程中只有网络重试的提示会留着，收到新内容说明重试已经成功
                                    session.processingStatus.value = null
                                    session.update { it.upsertMessage(replyNodeId, event.message) }
                                    session.replyMessageId.value = event.message.id
                                    // 通知等边缘副作用由 ChatNotificationManager 消费；
                                    // tryEmit 不挂起，事件丢失只影响单次通知更新，不能反压生成链
                                    appEventBus.tryEmit(
                                        AppEvent.ChatGenerationUpdate(conversationId, event.message, senderName)
                                    )
                                }

                                is AgentEvent.Retrying -> {
                                    diagnostics.record(conversationId, "agent", "retrying", turnToken, debugRequestId)
                                    logRetry(event.attempt)
                                    session.processingStatus.value = retryStatus(event.attempt)
                                }

                                is AgentEvent.Finished -> {
                                    Log.i(TAG, "runTurn: finished (${event.reason})")
                                    diagnostics.record(
                                        targetId = conversationId,
                                        phase = "agent_returned",
                                        kind = event.reason.debugStage(),
                                        turn = turnToken,
                                        requestId = debugRequestId,
                                    )
                                    generatedReplyId = event.message.id
                                    finishReason = event.reason
                                    val register = debugRequestId == null && event.reason is AgentFinishReason.AwaitingApproval &&
                                        request.tools.any { it.name == DEBUG_SEND_REQUEST_TOOL_NAME }
                                    val visibleMessage = if (register) {
                                        val existingCalls = request.messages.lastOrNull()?.getTools().orEmpty()
                                            .mapTo(mutableSetOf()) { it.toolCallId }
                                        registerDebugProposals(conversationId, event.message, existingCalls)
                                    } else event.message
                                    session.update { it.upsertMessage(replyNodeId, visibleMessage) }
                                    session.replyMessageId.value = event.message.id
                                    // Only newly registered local proposals can have a lease. Never replay persisted cards.
                                    if (register) {
                                        for (tool in visibleMessage.getTools()) {
                                            if (!tool.isPending || tool.toolName != DEBUG_SEND_REQUEST_TOOL_NAME ||
                                                tool.metadata?.get("debug_continuous")?.jsonPrimitive?.booleanOrNull != true
                                            ) continue
                                            val proposal = diagnostics.proposal(conversationId, tool.toolCallId) ?: continue
                                            if (proposal.leaseId == null) continue
                                            val decision = DebugCardDecision(tool.toolCallId, proposal.requestId, approved = true)
                                            if (resolveDebugSend(session, decision, automatic = true)) answeredAutomatically = true
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (answeredAutomatically && !session.state.value.isAwaitingToolApproval) {
                        // Continue in the same task; the agent consumes the saved Answered result, never executes the tool.
                        val latest = session.state.value
                        val index = latest.messageNodes.indexOfFirst { it.id == replyNodeId }
                        check(index >= 0 && latest.messageNodes[index].currentMessage.id == generatedReplyId)
                        target = ReplyTarget(latest.currentMessages.take(index + 1), replyNodeId)
                        finishReason = null
                        continue
                    }
                    if (finishReason != AgentFinishReason.Paused) break

                    stage = if (pendingAutoTrim != null) "trimming" else "compressing"
                    diagnostics.progress(debugRequestId, stage)
                    val trimPlan = pendingAutoTrim
                    diagnostics.record(conversationId, "context", stage, turnToken, debugRequestId,
                        count = trimPlan?.targets?.size, bytes = trimPlan?.freedBytes)
                    pendingAutoTrim = null
                    if (trimPlan != null) {
                        // 本地标记 + 落库：标记写在消息 metadata 里，水位线随会话持久化，只会前进不会回退。
                        // 不插检查点，下一次运行接着同一条回复继续写
                        applyAutoTrimPlan(session, trimPlan)
                        target = replyTargetOf(session.state.value, regenerateNodeId = null)
                        session.replyMessageId.value = target.continuedMessageId
                        // Previous provider usage includes the removed outputs; check the new projection instead.
                        if (!settings.enableAutoCompress || justCompressed ||
                            target.continuedMessageId == session.autoCompressedReplyId ||
                            !reachesAutoCompressThreshold(turn.model, requestFactory.estimateContextTokens(turn, target.history))
                        ) continue
                        diagnostics.record(conversationId, "context", "compressing", turnToken, debugRequestId)
                    }

                    // 压缩成功：检查点在末尾，新开一条回复；失败：接着刚才那条回复写
                    justCompressed = compressMidTurn(session)
                    target = replyTargetOf(session.state.value, regenerateNodeId = null)
                    session.replyMessageId.value = target.continuedMessageId
                }
            } catch (e: Exception) {
                session.markInterrupted(if (e is CancellationException) AssistantStopReason.CANCELLED else AssistantStopReason.ERROR)
                throw e
            } finally {
                withContext(NonCancellable) {
                    session.processingStatus.value = null
                    // 可能被取消了，或者意外结束，兜底保存
                    val finished = session.finishGeneration()
                    diagnostics.record(conversationId, "storage", "generation_saved", turnToken, debugRequestId)
                    refreshDiagnostics(session, phase = "saved")
                    // 生成结束：取消 Live Update 通知，后台时发送完成通知
                    appEventBus.emit(
                        AppEvent.ChatGenerationEnded(
                            conversationId = conversationId,
                            senderName = senderName,
                            contentPreview = finished.currentMessages.lastOrNull()
                                ?.toText()?.take(50)?.trim() ?: "",
                        )
                    )
                }
            }

            val reason = checkNotNull(finishReason)
            val execution = reason.debugExecution()
            val replyId = generatedReplyId
            val reply = if (debugRequestId != null && replyId != null && diagnostics.request(debugRequestId)?.shareReply == true) {
                session.state.value.getMessageNodeByMessageId(replyId)?.currentMessage
                    ?.takeIf { it.id == replyId && it.role == MessageRole.ASSISTANT }?.toText()
            } else null
            diagnostics.record(conversationId, "turn", reason.debugStage(), turnToken, debugRequestId)
            diagnostics.progress(debugRequestId, reason.debugStage(), execution, replyId, reply, persisted = true)
            // 等待审批时这一轮还没结束，标题、建议和记忆整理等审批之后再做
            if (reason == AgentFinishReason.StepLimitReached || reason == AgentFinishReason.Truncated) session.inbox.pause()
            if (reason == AgentFinishReason.Completed && debugRequestId == null) {
                sessionManager.launchWithSession(conversationId) { generateTitle(conversationId) }
                sessionManager.launchWithSession(conversationId) { generateSuggestion(conversationId) }
                if (turn.assistant.enableMemory) memoryConsolidationScheduler.onTurnFinished(session.state.value)
            }
            return TurnResult.Finished(reason)
        } catch (e: CancellationException) {
            diagnostics.record(conversationId, stage, "cancelled", turnToken, debugRequestId)
            diagnostics.progress(debugRequestId, stage, DebugExecution.CANCELLED)
            withContext(NonCancellable) { session.persistInterruption(AssistantStopReason.CANCELLED) }
            appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
            throw e
        } catch (e: InvalidMcpServerNamesException) {
            diagnostics.record(conversationId, stage, "context_failed", turnToken, debugRequestId, error = e)
            diagnostics.progress(debugRequestId, stage, DebugExecution.FAILED, error = e)
            session.persistInterruption(AssistantStopReason.ERROR)
            session.inbox.pause()
            addError(
                error = IllegalStateException(
                    context.getString(R.string.error_mcp_invalid_server_name, e.names.joinToString(", "))
                ),
                conversationId = conversationId,
            )
            return TurnResult.Failed
        } catch (e: Exception) {
            diagnostics.record(conversationId, stage, "request_failed", turnToken, debugRequestId, error = e)
            diagnostics.progress(debugRequestId, stage, DebugExecution.FAILED, error = e)
            // 兜底取消 Live Update 通知（生成开始前失败时上面的 finally 不会执行）
            appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
            session.inbox.pause()
            e.printStackTrace()
            session.persistInterruption(AssistantStopReason.ERROR)
            val target = session.state.value.messageNodes.lastOrNull()?.currentMessage
            addError(e, conversationId, title = context.getString(R.string.error_title_generation),
                resumeMessageId = target?.takeIf { it.id == session.replyMessageId.value && it.canContinueFromBreakpoint() }?.id)
            Logging.log(TAG, "runTurn: $e")
            Logging.log(TAG, e.stackTraceToString())
            return TurnResult.Failed
        } catch (e: OutOfMemoryError) {
            diagnostics.record(conversationId, stage, "request_failed", turnToken, debugRequestId, error = e)
            diagnostics.progress(debugRequestId, stage, DebugExecution.FAILED, error = e)
            // 组装请求体时一次性分配上百 MB（多张大图的 base64）会 OOM。它不是 Exception，
            // 不接住就只会落到 AppScope 打日志，界面看不到任何错误 (#2365)。
            // 抛出后那块大分配已随栈展开释放，可以继续运行
            appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
            session.inbox.pause()
            Log.e(TAG, "runTurn: out of memory", e)
            Logging.log(TAG, "runTurn: $e")
            addError(
                IllegalStateException(
                    "Out of memory while building the request. The conversation likely contains too many " +
                        "or too large images; remove some of them or start a new conversation.",
                    e
                ),
                conversationId,
                title = context.getString(R.string.error_title_generation)
            )
            return TurnResult.Failed
        }
    }

    // Setup may fail before the agent collector (and its finally) is entered.
    private suspend fun ConversationSession.persistInterruption(reason: AssistantStopReason) {
        val id = replyMessageId.value ?: return
        if (state.value.getMessageNodeByMessageId(id)?.messages?.find { it.id == id }?.stopReason == reason) return
        markInterrupted(reason)
        flush()
    }

    private fun ConversationSession.markInterrupted(reason: AssistantStopReason) {
        val id = replyMessageId.value ?: return
        update { conversation -> conversation.updateMessageById(id) { message ->
            (if (reason == AssistantStopReason.CANCELLED) message.withInterruptedTools() else message).copy(stopReason = reason)
        } }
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
                title = context.getString(R.string.error_title_tool_unavailable)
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

    // ---- 生成标题 ----

    suspend fun generateTitle(
        conversationId: Uuid,
        force: Boolean = false
    ): Unit = withContext(Dispatchers.IO) {
        withLoadedSession<Unit>(conversationId) { session ->
            val incarnation = session.incarnation
            val conversation = session.state.value
            if (!force && conversation.title.isNotBlank()) return@withLoadedSession

            val settings = settingsStore.awaitLoaded()
            // 关掉自动生成后只跳过对话结束时的自动调用，手动重新生成照常执行
            if (!force && !settings.enableAutoTitle) return@withLoadedSession

            runCatching {
                val title = metaGenerator.generateTitle(settings, conversation)
                // 只写标题这一列：这时可能已经在生成下一轮，不能把还没生成完的内容一起落库。
                // 生成期间会话被删除的话不写入
                session.updateMetadata(
                    transform = { it.copy(title = title) },
                    persist = { conversationRepo.updateTitle(conversationId, title) },
                    expectedIncarnation = incarnation,
                )
            }.onFailure {
                it.printStackTrace()
                addError(
                    error = it,
                    conversationId = conversationId,
                    title = context.getString(R.string.error_title_generate_title),
                    solution = ChatErrorSolution.CheckFastModelSettings,
                )
            }
        }
    }

    // ---- 生成建议 ----

    private suspend fun generateSuggestion(conversationId: Uuid): Unit = withContext(Dispatchers.IO) {
        sessionManager.withSession<Unit>(conversationId) { session ->
            runCatching {
                val settings = settingsStore.awaitLoaded()
                if (!settings.enableSuggestion) return@runCatching

                // 上一轮的建议在这一轮开始时已经清掉了
                ensureInitialized(session)
                val incarnation = session.incarnation
                val suggestions = metaGenerator.generateSuggestions(settings, session.state.value)
                    ?: return@runCatching

                // 只写建议这一列，理由同标题
                session.updateMetadata(
                    transform = { it.copy(chatSuggestions = suggestions) },
                    persist = { conversationRepo.updateChatSuggestions(conversationId, suggestions) },
                    expectedIncarnation = incarnation,
                )
            }.onFailure {
                it.printStackTrace()
            }
        }
    }

    // ---- 压缩对话历史 ----

    /**
     * 开始把上一个检查点之后的消息压缩成摘要检查点，不等它完成。
     *
     * 压缩和生成一样在会话的任务槽里跑：聊天页显示压缩中，切换对话、离开页面都不影响，停止生成可以取消；
     * 失败报告到这个对话的错误里。返回失败只表示没能开始，比如正在生成。
     *
     * [keepRecentMessages] 为 0 时压缩全部消息，请求和上一轮对话前缀一致，缓存命中最好；
     * 大于 0 时最近的这些消息不参与压缩、留在检查点之后，对话已经超出模型上下文、整段发不出去时用来缩小压缩请求。
     */
    suspend fun compressConversation(
        conversationId: Uuid,
        additionalPrompt: String,
        keepRecentMessages: Int = 0,
    ): Result<Unit> = runCatching {
        withLoadedSession(conversationId) { session ->
            synchronized(session) {
                // 生成中的回复还没写完，压缩不到它，检查点也不能插到它前面。
                // 等审批时允许压缩：保留区可以把待审批的工具留在检查点之后
                check(session.getJob() == null) { context.getString(R.string.chat_page_compress_blocked_generating) }
                launchCompressionJob(
                    session = session,
                    additionalPrompt = additionalPrompt,
                    keepRecentMessages = keepRecentMessages,
                    clearSuggestions = true,
                ) { result ->
                    // 停止生成取消的不算失败，addError 会忽略
                    result.onFailure { e ->
                        addError(e, session.id, title = context.getString(R.string.error_title_compress_conversation))
                    }
                }
            }
        }
    }

    /**
     * 压缩附件：把较早消息里的图片/视频/音频/文档标记为省略。
     *
     * 之后构建请求时这些部件会变成一行占位文本，从而降低单次请求体积；原文件仍在本地，
     * 用户可以点单张恢复。只处理真正会发给模型的那部分消息：最后一个压缩检查点之后，
     * 并按 contextMessageLimit 截断，保留最近 [keepRecentMessages] 条消息里的附件不动。
     */
    suspend fun compactAttachments(
        conversationId: Uuid,
        keepRecentMessages: Int = 6,
    ): Result<Unit> = runCatching {
        withLoadedSession<Unit>(conversationId) { session ->
            check(!session.isGenerating) {
                context.getString(R.string.chat_compact_attachments_blocked_generating)
            }

            val settings = settingsStore.awaitLoaded()
            val conversation = session.state.value
            val nodes = conversation.messageNodes
            val checkpointIndex = nodes.indexOfLast { it.currentMessage.isContextCheckpoint }
            val assistant = settings.getAssistantOf(conversation)
            val limit = assistant.contextMessageLimit

            val inRange = nodes.subList(checkpointIndex + 1, nodes.size)
            val window = if (limit > 0) inRange.takeLast(limit) else inRange
            val keep = keepRecentMessages.coerceAtLeast(0)
            val targets = window.dropLast(keep).filter { it.currentMessage.hasRestorableAttachments() }

            if (targets.isEmpty()) {
                throw IllegalStateException(
                    context.getString(R.string.chat_compact_attachments_nothing)
                )
            }

            val provider = settings.getChatModelOf(conversation)?.findProvider(settings.providers)
            val replacements = mutableMapOf<Uuid, UIMessage>()
            for (node in targets) {
                val message = node.currentMessage
                val updated = message.omitAttachments(provider)
                if (updated != message) replacements[message.id] = updated
            }

            session.update { latest ->
                latest.copy(
                    messageNodes = latest.messageNodes.map { node ->
                        val replaced = node.messages.map { message ->
                            replacements[message.id] ?: message
                        }
                        if (replaced == node.messages) node else node.copy(messages = replaced)
                    }
                )
            }
            session.flush()
        }
    }

    /** 恢复某个附件（清除「已省略」标记），让它重新参与请求 */
    suspend fun restoreAttachment(
        conversationId: Uuid,
        messageId: Uuid,
        partIndex: Int,
    ): Result<Unit> = runCatching {
        withLoadedSession<Unit>(conversationId) { session ->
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
    }

    /**
     * 裁剪历史：把较早消息中大体积的工具调用输出（文件读取、终端输出、网页搜索/抓取等）及服务端搜索结果标记为已裁剪。
     *
     * 请求时这些输出会被替换成一行简短占位文本，保留消息正文、推理签名与工具入参骨架；
     * 本地会话里的原始工具输出保持不变，界面渲染、搜索引用角标与工具详情预览不受影响。
     */
    suspend fun trimHistory(
        conversationId: Uuid,
        keepRecentMessages: Int = 4,
    ): Result<Unit> = runCatching {
        withLoadedSession<Unit>(conversationId) { session ->
            check(!session.isGenerating) {
                context.getString(R.string.chat_trim_history_blocked_generating)
            }

            val settings = settingsStore.awaitLoaded()
            val conversation = session.state.value
            val assistant = settings.getAssistantOf(conversation)
            val provider = settings.getChatModelOf(conversation)?.findProvider(settings.providers)
            val candidates = conversation.currentMessages.selectTrimHistoryCandidates(
                contextMessageLimit = assistant.contextMessageLimit,
                keepRecentMessages = keepRecentMessages,
            )

            val replacements = mutableMapOf<Uuid, UIMessage>()
            for (message in candidates) {
                if (!message.hasTrimmableHistory(provider)) continue
                val updated = message.trimHistoryOutputs(provider)
                if (updated != message) replacements[message.id] = updated
            }

            if (replacements.isEmpty()) {
                throw IllegalStateException(
                    context.getString(R.string.chat_trim_history_nothing)
                )
            }

            session.update { latest ->
                latest.copy(
                    messageNodes = latest.messageNodes.map { node ->
                        val replaced = node.messages.map { message ->
                            replacements[message.id] ?: message
                        }
                        if (replaced == node.messages) node else node.copy(messages = replaced)
                    }
                )
            }
            session.flush()
        }
    }

    /** 恢复某个被「裁剪历史」标记过的工具调用/搜索结果，让完整输出重新参与请求 */
    suspend fun restoreTrimmedTool(
        conversationId: Uuid,
        messageId: Uuid,
        toolCallId: String,
    ): Result<Unit> = runCatching {
        withLoadedSession<Unit>(conversationId) { session ->
            session.update { latest ->
                latest.updateMessageById(messageId) { message ->
                    message.copy(
                        parts = message.parts.map { part ->
                            val matches = when (part) {
                                is UIMessagePart.Tool -> part.toolCallId == toolCallId
                                is UIMessagePart.ServerTool -> part.toolCallId == toolCallId
                                else -> false
                            }
                            if (matches) part.restoreTrimmedHistory() else part
                        }
                    )
                }
            }
            session.flush()
        }
    }

    /**
     * 回复结束后上下文占用达到设置的比例时开一个任务自动压缩，返回这个任务；不需要压缩时返回 null。
     * 上一轮失败或被停止时队列是暂停的，这时不压缩，等用户恢复队列、下一轮结束后再看。
     */
    private fun launchAutoCompressIfNeeded(session: ConversationSession): Job? {
        synchronized(session) {
            val settings = settingsStore.settingsFlow.value
            if (!settings.enableAutoCompress || !session.isInitialized) return null
            if (!session.canStartNextTurn || session.inbox.state.value.paused) return null
            val conversation = session.state.value
            val reply = conversation.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT } ?: return null
            if (reply.id == session.autoCompressedReplyId) return null
            // 已经压缩过的话检查点在回复之后，这里取到的是 null
            val model = settings.getChatModelOf(conversation) ?: return null
            if (!reachesAutoCompressThreshold(model, conversation.lastContextTokens())) return null

            val keep = autoKeepCount(conversation.currentMessages) ?: return null
            session.autoCompressedReplyId = reply.id
            return launchCompressionJob(
                session = session,
                additionalPrompt = "",
                // 自动压缩保留最近一整轮用户请求 + 助手回复，避免下一轮只能依赖摘要继续。
                keepRecentMessages = keep,
                clearSuggestions = false,
            ) { result ->
                result.onFailure { e ->
                    Log.w(TAG, "Auto compression failed", e)
                    // 这一轮的回复已经完成，压缩失败不暂停队列；取消时 addError 会忽略
                    addError(e, session.id, title = context.getString(R.string.error_title_auto_compress))
                }
            }
        }
    }

    /**
     * 开一个压缩任务占住任务槽，调用方须持有会话锁并确认槽是空的。
     *
     * 和生成共用任务槽：期间界面显示加载中，新消息照常排队、压缩完再发，停止生成能取消它，
     * 重新生成会取消它，审批会排在它后面。[onResult] 恰好调用一次，取消时收到 CancellationException。
     * 失败只交给 [onResult]，任务本身正常结束，免得被当成生成失败暂停收件箱。
     */
    private fun launchCompressionJob(
        session: ConversationSession,
        additionalPrompt: String,
        keepRecentMessages: Int,
        clearSuggestions: Boolean,
        onResult: (Result<Unit>) -> Unit,
    ): Job {
        // 成功回调之后、任务结束之前被取消的话完成回调还会再报一次取消，只认第一次
        val delivered = AtomicBoolean(false)
        val deliver = { result: Result<Unit> -> if (delivered.compareAndSet(false, true)) onResult(result) }
        val job = launchGenerationJob(conversationId = session.id, activity = SessionActivity.Compressing) {
            session.processingStatus.value = context.getString(R.string.chat_page_compressing)
            try {
                insertCompressionCheckpoint(session, additionalPrompt, keepRecentMessages, clearSuggestions)
                deliver(Result.success(Unit))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                deliver(Result.failure(e))
            } finally {
                session.processingStatus.value = null
            }
        }
        // 包括任务还没进入函数体就被取消的情况
        job.invokeOnCompletion { cause -> if (cause != null) deliver(Result.failure(cause)) }
        session.setJob(job, activity = SessionActivity.Compressing)
        return job
    }

    private fun reachesAutoCompressThreshold(model: Model, contextTokens: Int?): Boolean {
        val settings = settingsStore.settingsFlow.value
        if (!settings.enableAutoCompress || contextTokens == null || model.contextLength <= 0) return false
        return contextTokens >= model.contextLength * settings.autoCompressThreshold
    }

    /** Auto handoffs leave the most recent exchange intact, including its user message. */
    private fun autoKeepCount(messages: List<UIMessage>): Int? {
        val active = messages.activeContext()
        var cut = active.size - AUTO_COMPRESSION_KEEP_RECENT_MESSAGES
        while (cut > 0 && active[cut].role != MessageRole.USER) cut--
        if (cut <= 0 || active[cut].isContextCheckpoint || active.take(cut).all { it.isContextCheckpoint }) return null
        return active.size - cut
    }

    private suspend fun planAutoTrimForStep(
        session: ConversationSession,
        turn: ChatTurnContext,
        contextTokens: Int?,
    ): AutoTrimPlan? {
        val config = turn.assistant.autoTrimConfig()
        if (!config.isEnabled || contextTokens == null || contextTokens < config.contextTokens) return null
        val window = session.state.value.currentMessages.activeContext().filterNot { it.isContextCheckpoint }
        // 统计要遍历大文本，放到 IO 线程算
        val stats = withContext(Dispatchers.IO) {
            window.inspectHistoryTrim(turn.providerSetting)
        }
        return stats.planAutoTrim(config = config, contextTokens = contextTokens)
    }

    /** 把一次自动裁剪计划写进会话并落库 */
    private suspend fun applyAutoTrimPlan(session: ConversationSession, plan: AutoTrimPlan) {
        session.update { latest ->
            val trimmed = latest.currentMessages.applyAutoTrim(plan)
            if (trimmed == latest.currentMessages) {
                latest
            } else {
                val byId = trimmed.associateBy { it.id }
                latest.copy(
                    messageNodes = latest.messageNodes.map { node ->
                        val replaced = node.messages.map { byId[it.id] ?: it }
                        if (replaced == node.messages) node else node.copy(messages = replaced)
                    }
                )
            }
        }
        session.flush()
    }

    /**
     * 一轮回复的中途压缩上下文：这时回复里的工具都已经执行完，把到它为止的全部消息压成检查点。
     * 在生成任务里直接做，任务槽和前台服务一直占着，停止生成同样能取消。
     *
     * @return 是否压缩成功；失败时报告错误，这一轮照常继续
     */
    private suspend fun compressMidTurn(session: ConversationSession): Boolean {
        val reply = session.state.value.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
        session.autoCompressedReplyId = reply?.id
        // 压缩前把已经生成的内容存下来
        session.finishGeneration()
        session.setActivity(SessionActivity.Compressing)
        session.processingStatus.value = context.getString(R.string.chat_page_compressing)
        return try {
            insertCompressionCheckpoint(
                session = session,
                additionalPrompt = "",
                keepRecentMessages = 0,
                clearSuggestions = false,
                midTurn = true,
            )
            true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Mid-turn compression failed", e)
            addError(e, session.id, title = context.getString(R.string.error_title_auto_compress))
            false
        } finally {
            session.processingStatus.value = null
            // 被取消时任务槽可能已经换成别的任务，不能改它的状态
            if (currentCoroutineContext().isActive) session.setActivity(SessionActivity.Generating)
        }
    }

    /**
     * 把上一个检查点之后、最近 [keepRecentMessages] 条之前的消息压缩成摘要检查点。
     * 只在占着任务槽的任务里调用：期间别的生成开始时会先取消它，提交时不用再检查是否在生成。
     */
    private suspend fun insertCompressionCheckpoint(
        session: ConversationSession,
        additionalPrompt: String,
        keepRecentMessages: Int,
        clearSuggestions: Boolean,
        midTurn: Boolean = false,
    ) {
        val conversation = session.state.value
        val nodes = conversation.messageNodes
        val checkpointIndex = nodes.indexOfLast { it.currentMessage.isContextCheckpoint }
        // 压缩范围是 (checkpointIndex, endIndex)，之后的节点原样保留
        val endIndex = nodes.size - keepRecentMessages.coerceAtLeast(0)
        // 上一个检查点之后没有可压缩的消息
        if (endIndex <= checkpointIndex + 1) {
            throw IllegalStateException(
                context.getString(
                    if (keepRecentMessages > 0) {
                        R.string.chat_page_compress_not_enough_messages
                    } else {
                        R.string.chat_page_compress_nothing_to_compress
                    }
                )
            )
        }
        // 未完成的工具调用没有结果，请求会被服务端拒绝；压到检查点之前也再不会执行。
        // 保留区里的不发给压缩请求，压缩后照常留在检查点之后，不用检查
        check(nodes.subList(checkpointIndex + 1, endIndex).none { node ->
            node.currentMessage.getTools().any { it.isPending || it.canResumeExecution }
        }) { context.getString(R.string.chat_page_compress_handle_pending_tools) }

        // 压缩请求只接收上一个检查点和本次明确选择的历史范围，不能在请求构造器里再按消息数静默截断。
        val currentMessages = conversation.currentMessages
        val previousCheckpoint = currentMessages.getOrNull(checkpointIndex)
        val sourceMessages = buildList {
            previousCheckpoint?.let(::add)
            addAll(currentMessages.subList(checkpointIndex + 1, endIndex))
        }
        val turn = requestFactory.createContext(settingsStore.awaitLoaded(), conversation, forCompression = true)
        val summary = requestFactory.generateCompressionSummary(
            turn = turn,
            messages = sourceMessages,
            compressPrompt = buildCompressPrompt(
                additionalPrompt = additionalPrompt,
                locale = Locale.getDefault().displayName,
                midTurn = midTurn,
            ),
        )
        val checkpointInfo = ContextCheckpointInfo(
            fromMessageId = currentMessages.getOrNull(checkpointIndex + 1)?.id,
            toMessageId = currentMessages.getOrNull(endIndex - 1)?.id,
            sourceMessageCount = (endIndex - checkpointIndex - 1).coerceAtLeast(0),
        )

        // 原消息原样保留，摘要插在压缩范围的最后一条消息之后。摘要生成期间对话可能已变化，
        // 因此按节点定位插入到最新状态。
        session.update { latest ->
            check(latest.currentMessages.take(endIndex) == currentMessages.take(endIndex)) {
                context.getString(R.string.chat_page_compress_conversation_changed)
            }
            val updated = latest.insertContextCheckpoint(
                afterNodeId = nodes[endIndex - 1].id,
                summary = summary,
                checkpointInfo = checkpointInfo,
            ) ?: throw IllegalStateException(
                context.getString(R.string.chat_page_compress_conversation_changed)
            )
            if (clearSuggestions) updated.copy(chatSuggestions = emptyList()) else updated
        }
        session.flush()
    }

    // ---- 聊天页配置 ----

    /**
     * 聊天页对助手的修改：会话持有的字段只改当前会话，其余写回助手设置。
     *
     * @param update 接收会话视角下的助手，返回修改后的助手
     */
    suspend fun updateChatAssistant(conversationId: Uuid, update: (Assistant) -> Assistant) {
        withLoadedSession(conversationId) { session ->
            val settings = settingsStore.awaitLoaded()
            val conversation = session.state.value
            val stored = settings.getStoredAssistantOf(conversation)
            val updated = update(settings.getAssistantOf(conversation))
            val assistant = updated.withoutConversationFields(conversation, stored)
            session.updateMetadata(
                transform = { it.withAssistantUpdate(updated, settings) },
                persist = conversationRepo::updateConversationConfig,
            )
            if (assistant != stored) {
                settingsStore.update { latest ->
                    latest.copy(assistants = latest.assistants.map { if (it.id == assistant.id) assistant else it })
                }
            }
        }
    }

    /**
     * 切换搜索方式，传 null 的一项保持不变。
     * 模型内置搜索在会话开始前是模型自身的开关，开始后固定在会话上。
     */
    suspend fun updateChatSearch(
        conversationId: Uuid,
        enableWebSearch: Boolean? = null,
        builtInSearch: Boolean? = null,
    ) {
        withLoadedSession(conversationId) { session ->
            val conversation = session.state.value
            if (conversation.config != null) {
                session.updateMetadata(
                    transform = {
                        it.copy(
                            config = it.config?.let { config ->
                                config.copy(
                                    enableWebSearch = enableWebSearch ?: config.enableWebSearch,
                                    builtInSearch = builtInSearch ?: config.builtInSearch,
                                )
                            }
                        )
                    },
                    persist = conversationRepo::updateConversationConfig,
                )
                return@withLoadedSession
            }
            settingsStore.update { settings ->
                val assistant = settings.getAssistantOf(conversation)
                val model = settings.getChatModelOf(conversation)
                settings.copy(
                    assistants = if (enableWebSearch == null) {
                        settings.assistants
                    } else {
                        settings.assistants.map {
                            if (it.id == assistant.id) it.copy(enableWebSearch = enableWebSearch) else it
                        }
                    },
                    providers = if (builtInSearch == null || model == null) {
                        settings.providers
                    } else {
                        settings.providers.map { provider ->
                            provider.editModel(
                                model.copy(
                                    tools = if (builtInSearch) {
                                        model.tools + BuiltInTools.Search
                                    } else {
                                        model.tools - BuiltInTools.Search
                                    }
                                )
                            )
                        }
                    },
                )
            }
        }
    }

    // 工作目录和配置一起按列落库；还没落过库的新会话先留在内存里，发出第一条消息时一起写入
    suspend fun updateWorkspaceCwd(conversationId: Uuid, workspaceCwd: String?) {
        withLoadedSession(conversationId) { session ->
            session.updateMetadata(
                transform = { it.copy(workspaceCwd = workspaceCwd) },
                persist = conversationRepo::updateConversationConfig,
            )
        }
    }

    // 会话级本机存储 (/sdcard 只读) 与只读状态探针 (host-sh) 挂载开关；随当前对话配置持久化，新对话默认关闭
    suspend fun updateWorkspaceHostAccess(conversationId: Uuid, enabled: Boolean) {
        if (enabled) {
            hostPrivilegeManager?.ensurePrivilegedAccess(interactive = true)
        }
        withLoadedSession(conversationId) { session ->
            val settings = settingsStore.awaitLoaded()
            session.updateMetadata(
                transform = { current ->
                    val base = if (session.existsInDatabase && current.config == null) {
                        current.bindConfig(settings)
                    } else {
                        current
                    }
                    base.copy(
                        workspaceHostAccess = enabled,
                        config = base.config?.copy(workspaceHostAccess = enabled),
                    )
                },
                persist = conversationRepo::updateConversationConfig,
            )
        }
    }

    suspend fun updateConversationSystemPrompt(conversationId: Uuid, systemPrompt: String?) {
        updateColumn(
            conversationId = conversationId,
            transform = { it.copy(customSystemPrompt = systemPrompt) },
            persist = { conversationRepo.updateCustomSystemPrompt(conversationId, systemPrompt) },
        )
    }

    suspend fun updateTitle(conversationId: Uuid, title: String) {
        updateColumn(
            conversationId = conversationId,
            transform = { it.copy(title = title) },
            persist = { conversationRepo.updateTitle(conversationId, title) },
        )
    }

    /**
     * 用户在聊天页改的单列字段：已落库的会话只写这一列，生成中也不会顺带写入还没生成完的回复；
     * 还没落过库的新会话整份落库，留下记录（没有内容的新会话仍然不写）。
     */
    private suspend fun updateColumn(
        conversationId: Uuid,
        transform: (Conversation) -> Conversation,
        persist: suspend () -> Unit,
    ) {
        withLoadedSession(conversationId) { session ->
            session.updateMetadata(transform, persist = { persist() })
            if (!session.existsInDatabase) session.flush()
        }
    }

    // ---- 会话元数据 ----

    private suspend fun updateConversationMetadata(
        conversationId: Uuid,
        transform: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
    ) {
        withLoadedSession(conversationId, createIfMissing = false) { session ->
            session.updateMetadata(transform, persist)
        }
    }

    suspend fun toggleConversationPinned(conversationId: Uuid) {
        updateConversationMetadata(
            conversationId = conversationId,
            transform = { it.copy(isPinned = !it.isPinned) },
            persist = { conversationRepo.updatePinStatus(conversationId, it.isPinned) },
        )
    }

    suspend fun moveConversationToAssistant(conversationId: Uuid, assistantId: Uuid) {
        updateConversationMetadata(
            conversationId = conversationId,
            // 文件夹属于助手，移动后清除原助手的文件夹归属。
            transform = { it.copy(assistantId = assistantId, folderId = null) },
            persist = { conversationRepo.updateConversationAssistant(conversationId, it.assistantId) },
        )
    }

    /**
     * 移动会话到文件夹（folderId 为 null 表示移出到未归类）。
     * 有 session 的会话先改内存，免得之后整份落库时写回旧的文件夹；没有的只改这一列，不必加载整个会话。
     */
    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        if (sessionManager.get(conversationId) == null) {
            conversationRepo.updateConversationFolderId(conversationId, folderId)
            // 写库期间页面可能刚好打开了这个会话，加载时读到的可能是旧值，再同步一次内存
            if (sessionManager.get(conversationId) == null) return
        }
        updateConversationMetadata(
            conversationId = conversationId,
            transform = { it.copy(folderId = folderId) },
            persist = { conversationRepo.updateConversationFolderId(conversationId, folderId) },
        )
    }

    /**
     * 还没开始的新会话跟随抽屉里选中的文件夹，首次落库时归入；已经落库的会话不受影响，移动走 [moveConversationToFolder]。
     */
    suspend fun updateDraftConversationFolder(conversationId: Uuid, folderId: Uuid?) {
        val folder = folderId?.let { folderRepository.getFolderById(it) }
        withLoadedSession(conversationId) { session ->
            session.updateDraft { latest ->
                // 文件夹属于助手：已被删除或不属于会话的助手时不归入
                val target = folder?.takeIf { it.assistantId == latest.assistantId }?.id
                if (latest.folderId == target) latest else latest.copy(folderId = target)
            }
        }
    }

    /**
     * 文件夹内是否存在正在生成回复的会话。
     * 仅活跃 session 可能在生成；内存态 folderId 为权威（移动会先同步内存态）。
     */
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean {
        return sessionManager.snapshot().any { it.isGenerating && it.state.value.folderId == folderId }
    }

    /**
     * 删除文件夹（folder_id 归属会被清空，会话本身保留）。
     * 已加载的会话先改内存再删库，之后落库不会写回已删除的文件夹。
     */
    suspend fun deleteFolder(folderId: Uuid) {
        sessionManager.snapshot()
            .filter { it.isInitialized && it.state.value.folderId == folderId }
            .forEach { session ->
                // 这一列由下面删文件夹时统一清空，这里只改内存，不让会话因此变成有未落库的修改
                session.updateMetadata(
                    transform = { if (it.folderId == folderId) it.copy(folderId = null) else it },
                    persist = {},
                )
            }
        folderRepository.deleteFolder(folderId)
    }

    // ---- 删除会话 ----

    /**
     * 删除会话：停掉生成后在会话的写锁内删库，内存换成一个还没落过库的新会话。
     * 还停在这个会话上的页面看到的是空会话，之后再发消息会新建记录，不会写回已删除的那条。
     */
    suspend fun deleteConversation(conversationId: Uuid) {
        diagnostics.revokeConversation(conversationId)
        val discardedDraftUrls = chatDraftManager.discard(DraftKey.Conversation(conversationId))
        val session = sessionManager.getOrCreate(conversationId)
        discardQueuedMessages(session)
        session.replace(newConversation(conversationId), existsInDatabase = false) { previous ->
            conversationRepo.getConversationById(conversationId)?.let { conversationRepo.deleteConversation(it) }
            // 数据库那份不知道只在内存里出现过的附件
            previous?.let { filesManager.deleteChatFiles(it.files) }
        }
        sessionManager.removeIfIdle(session)
        // [FORK-MERGE-POLICY: DRAFTS & HOST-SHELL] ChatDraftManager.discard above notifies active ChatVM via onDiscarded;
        // also clear conversation-scoped host shell approvals here.
        cleanupUnreferencedAttachmentUrls(discardedDraftUrls)
        shellApprovalStore?.clearConversation(conversationId.toString())
        // 后台命令随会话一起终止, 撤销删除也不会恢复; 终止要等宽限期, 不阻塞删除
        appScope.launch { backgroundShellManager.killConversation(conversationId) }
    }

    fun discardAssistantNewChatDraft(assistantId: Uuid) {
        val discardedUrls = chatDraftManager.discard(DraftKey.NewChat(assistantId))
        cleanupUnreferencedAttachmentUrls(discardedUrls)
    }

    suspend fun deleteConversationsOfAssistant(assistantId: Uuid) {
        val persisted = conversationRepo.getConversationsOfAssistant(assistantId).first().map { it.id }
        val loaded = sessionManager.snapshot()
            .filter { it.isInitialized && it.state.value.assistantId == assistantId }
            .map { it.id }
        (persisted + loaded).distinct().forEach { deleteConversation(it) }
    }

    private fun discardQueuedMessages(session: ConversationSession) {
        session.inbox.pause()
        session.inbox.state.value.messages.forEach { queued ->
            (session.inbox.remove(queued.id) as? QueuedMessage)?.let(::cleanupQueuedAttachments)
        }
        session.inbox.takeNotices()
    }

    // ---- 翻译消息 ----

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        appScope.launch(Dispatchers.IO) {
            sessionManager.withSession<Unit>(conversationId) { session ->
                try {
                    ensureInitialized(session)
                    val settings = settingsStore.awaitLoaded()

                    val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n\n") { it.text }
                        .trim()

                    if (messageText.isBlank()) return@withSession

                    val loadingText = context.getString(R.string.translating)
                    session.update { it.withTranslation(message.id, loadingText) }

                    translationHandler.translateText(
                        settings = settings,
                        sourceText = messageText,
                        targetLanguage = targetLanguage
                    ) { translatedText ->
                        session.update { it.withTranslation(message.id, translatedText) }
                    }.collect()

                    session.flush()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (session.isInitialized) session.update { it.withTranslation(message.id, null) }
                    addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
                }
            }
        }
    }

    suspend fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        mutate(conversationId) { it.withTranslation(messageId, null) }
    }

    // ---- 消息操作 ----

    suspend fun setGoogleThoughtSignaturesIgnored(
        conversationId: Uuid,
        messageId: Uuid,
        ignored: Boolean,
    ): Result<Unit> = runCatching {
        withLoadedSession<Unit>(conversationId) { session ->
            session.update { latest ->
                check(!session.isGenerating) {
                    context.getString(R.string.chat_message_signature_blocked_generating)
                }
                latest.withGoogleThoughtSignaturesIgnored(messageId, ignored)
            }
            session.flush()
        }
    }

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>
    ) {
        if (parts.isEmptyInputMessage()) return
        val settings = settingsStore.awaitLoaded()

        mutate(conversationId) { conversation ->
            conversation.editMessage(messageId, parts.replaceUserRegexes(settings.getStoredAssistantOf(conversation)))
        }
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation {
        val source = withLoadedSession(conversationId) { it.state.value }
        val existingTitles = conversationRepo.getTitlesOfAssistant(source.assistantId)
        val fork = source.fork(messageId, existingTitles, copyFile = ::copyChatFile)
            ?: throw NotFoundException("Message not found")
        // 新会话直接落库，打开时再从数据库加载
        val forkConversation = conversationStore.prepareWrite()(fork)
        conversationRepo.insertConversation(forkConversation)
        memoryConsolidationScheduler.onConversationForked(forkConversation)
        return forkConversation
    }

    private fun copyChatFile(url: String): String =
        filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()?.toString() ?: url

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        mutate(conversationId) { conversation ->
            val targetNode = conversation.messageNodes.firstOrNull { it.id == nodeId }
                ?: throw NotFoundException("Message node not found")
            if (selectIndex !in targetNode.messages.indices) {
                throw BadRequestException("Invalid selectIndex")
            }
            if (targetNode.selectIndex == selectIndex) return@mutate conversation
            conversation.selectBranch(nodeId, selectIndex)
        }
    }

    // 收藏记录在单独的表里，节点上的标记只用于显示，不需要落库
    suspend fun setNodeFavorite(conversationId: Uuid, nodeId: Uuid, favorite: Boolean) {
        val session = sessionManager.get(conversationId)?.takeIf { it.isInitialized } ?: return
        session.updateMetadata(transform = { it.withNodeFavorite(nodeId, favorite) }, persist = {})
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        mutate(conversationId) { conversation ->
            conversation.deleteMessage(messageId)
                ?: if (failIfMissing) throw NotFoundException("Message not found") else conversation
        }
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
    ) {
        deleteMessage(conversationId, message.id, failIfMissing = false)
    }

    // 不清理会话缓存
    suspend fun stopGeneration(conversationId: Uuid) {
        val session = sessionManager.get(conversationId) ?: return
        val jobs = synchronized(session) {
            session.inbox.pause()
            session.cancelJobs()
        }
        if (jobs.isEmpty()) {
            refreshDiagnostics(session)
            return
        }
        jobs.forEach { it.join() }
        // runTurn marks its own reply and flushes before releasing the job. Never mutate
        // the current tail here: a new turn could have started while joining the old job(s).
    }
}
