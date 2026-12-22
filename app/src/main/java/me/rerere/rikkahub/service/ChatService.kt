package me.rerere.rikkahub.service

import android.app.Application
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.net.toFile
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
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextAction
import me.rerere.rikkahub.data.ai.context.ContextCommand
import me.rerere.rikkahub.data.ai.context.ContextResponse
import me.rerere.rikkahub.data.ai.context.applyCommand
import me.rerere.rikkahub.data.ai.context.estimateText
import me.rerere.rikkahub.data.ai.context.summarySource
import me.rerere.rikkahub.data.ai.context.target
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.partRef
import me.rerere.rikkahub.data.ai.context.manualTrim
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.ai.ui.prepareForResume
import me.rerere.ai.ui.canContinueFromBreakpoint
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.model.recoverInterruptedTurn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.ConversationMetaGenerator
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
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
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.omitAttachments
import me.rerere.rikkahub.data.model.replaceUserRegexes
import me.rerere.rikkahub.data.model.restoreAttachment
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.updateMessageById
import me.rerere.rikkahub.data.model.withAssistantUpdate
import me.rerere.rikkahub.data.model.withGoogleThoughtSignaturesIgnored
import me.rerere.rikkahub.data.model.withNodeFavorite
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
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import kotlin.uuid.Uuid

private const val TAG = "ChatService"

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

    private class InFlightForkPin(
        val sourceConversationId: Uuid,
        val attachmentUrls: Set<String>,
    )

    private val inFlightForkLock = Any()
    private val inFlightForks = LinkedHashSet<InFlightForkPin>()

    private val referenceCleanupStore = PendingReferenceCleanupStore(
        storageFile = PendingReferenceCleanupStore.defaultFile(context.noBackupFilesDir),
        json = JsonInstant,
    )

    private val referenceCleanupEnv = object : ReferenceCleanupEnvironment {
        override val uploadsDir: File
            get() = context.filesDir.resolve(FileFolders.UPLOAD)

        override suspend fun settingsReferencedUrls(): Set<String> =
            settingsStore.awaitLoaded().referencedLocalFileUrls()

        override suspend fun hasDatabaseFileReference(url: String): Boolean =
            conversationRepo.hasFileReference(url)

        override fun liveMemoryFileReferences(): Set<String> {
            val forkUrls = synchronized(inFlightForkLock) {
                inFlightForks.flatMapTo(LinkedHashSet()) { it.attachmentUrls }
            }
            val sessionUrls = sessionManager.snapshot().flatMap { session ->
                session.committed.value.messageNodes.flatMap { node -> node.messages.flatMap { it.parts } } +
                    session.inbox.state.value.messages.flatMap { it.parts } +
                    listOfNotNull(session.submittingMessage).flatMap { it.parts }
            }.localFileUrls()
            return sessionUrls + chatDraftManager.allReferencedLocalFileUrls() + forkUrls
        }

        override suspend fun deleteUploadedFile(file: File): Boolean =
            filesManager.deleteUploadedFile(file)

        override suspend fun conversationExistsInDatabase(conversationId: Uuid): Boolean =
            conversationRepo.existsConversationById(conversationId)

        override suspend fun hasDatabaseArchiveReference(conversationId: Uuid, archiveId: String): Boolean =
            conversationRepo.hasArchiveReference(conversationId, archiveId)

        override fun liveArchiveState(
            conversationId: Uuid,
            activeFlushConversationId: Uuid?,
        ): LiveArchiveState {
            val pinnedByFork = synchronized(inFlightForkLock) {
                inFlightForks.any { it.sourceConversationId == conversationId }
            }
            val session = sessionManager.get(conversationId)
            val busy = pinnedByFork || (conversationId != activeFlushConversationId && session?.isGenerating == true)
            return LiveArchiveState(
                busy = busy,
                referencedArchiveIds = session?.committed?.value?.toolArchiveIds().orEmpty(),
            )
        }

        override suspend fun deleteArchives(conversationId: Uuid, archiveIds: Set<String>): Boolean =
            conversationRepo.deleteToolArchives(conversationId, archiveIds)

        override suspend fun listStoredArchiveIds(conversationId: Uuid): Set<String>? =
            conversationRepo.listToolArchiveIds(conversationId)

        override suspend fun hasCompleteReadableNodes(conversationId: Uuid): Boolean =
            conversationRepo.hasCompleteReadableNodes(conversationId)

        override suspend fun deleteConversationArchives(conversationId: Uuid): Boolean =
            conversationRepo.deleteConversationToolArchives(conversationId)
    }

    internal suspend fun reconcilePendingReferenceCleanups(
        scopeConversationId: Uuid? = null,
        activeFlushConversationId: Uuid? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        referenceCleanupStore.reconcile(
            env = referenceCleanupEnv,
            scopeConversationId = scopeConversationId,
            activeFlushConversationId = activeFlushConversationId,
        )
    }

    private val conversationStore = object : ConversationStore {
        override suspend fun prepareWrite(): (Conversation) -> Conversation {
            // 会话落库即视为开始，此时把助手的配置固定到会话上
            val settings = settingsStore.awaitLoaded()
            return { it.bindConfig(settings).fillModelSnapshots(settings) }
        }

        override suspend fun hasPendingMaintenance(conversationId: Uuid): Boolean =
            conversationRepo.hasPendingIndex(conversationId.toString()) ||
                referenceCleanupStore.hasPendingFor(conversationId)

        override suspend fun beforeWrite(
            conversationId: Uuid,
            removed: RemovedConversationReferences,
            reason: ConversationWriteReason,
        ): Any? = referenceCleanupStore.stageBeforeCommit(conversationId, removed)

        override suspend fun endWrite(stageToken: Any?) {
            referenceCleanupStore.releaseCommitStage(stageToken as? Long)
        }

        override suspend fun write(previous: Conversation?, current: Conversation, reason: ConversationWriteReason) {
            conversationRepo.commitConversation(previous, current, rewriteKnown = reason == ConversationWriteReason.RECOVERY)
        }

        override suspend fun afterWrite(
            previous: Conversation?, current: Conversation, reason: ConversationWriteReason,
        ): Boolean = afterWrite(previous, current, diffRemovedReferences(previous, current), reason)

        override suspend fun afterWrite(
            previous: Conversation?,
            current: Conversation,
            removed: RemovedConversationReferences,
            reason: ConversationWriteReason,
        ): Boolean {
            check(reason != ConversationWriteReason.CHECKPOINT)
            return withContext(Dispatchers.IO) {
                maintainCommittedConversation(
                    current = current,
                    removed = removed,
                    reconcileIndex = conversationRepo::reconcilePendingIndex,
                    reconcileReferences = { candidates ->
                        referenceCleanupStore.ensureRecorded(current.id, candidates)
                        reconcilePendingReferenceCleanups(
                            scopeConversationId = current.id,
                            activeFlushConversationId = current.id,
                        )
                    },
                )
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
        if (PendingReferenceCleanupStore.hasPendingFile(context.noBackupFilesDir)) {
            appScope.launch(Dispatchers.IO) {
                try {
                    reconcilePendingReferenceCleanups()
                } catch (_: Exception) {
                }
            }
        }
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
        if (session.committed.value.isAwaitingToolApproval) {
            session.inbox.failReplyWaiters(context.getString(R.string.chat_page_voice_tool_approval))
        }
        appScope.launch {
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

    fun observeCommitted(conversationId: Uuid): StateFlow<Conversation> =
        sessionManager.observeCommitted(conversationId)

    internal fun observeDisplay(conversationId: Uuid): Flow<ConversationDisplay> =
        sessionManager.observeDisplay(conversationId)

    /** 会话的最新内容：已加载的以内存为准，否则读数据库 */
    suspend fun getConversation(conversationId: Uuid): Conversation? =
        sessionManager.get(conversationId)?.takeIf { it.isInitialized }?.committed?.value
            ?: conversationRepo.getConversationById(conversationId)

    suspend fun authorizeDiagnostics(observerId: Uuid, targetId: Uuid): String? {
        if (observerId == targetId) return null
        return sessionManager.withSession(targetId) { target ->
            ensureInitialized(target)
            if (!target.existsInDatabase) return@withSession null
            diagnostics.authorizeWithHistory(observerId, targetId, buildDiagnosticSnapshot(target))
        }
    }

    internal suspend fun readDebug(observer: Uuid, args: JsonObject): String = withContext(Dispatchers.Default) {
        val target = args.stringArg("target")
        val denied = """{"error":"unknown_target"}"""
        val id = diagnostics.snapshotFor(observer, target)?.conversationId ?: return@withContext denied
        withLoadedSession(id, createIfMissing = false) { session ->
            val chat = session.committed.value
            if (!session.existsInDatabase || chat.id != id) return@withLoadedSession denied
            val view = debugReadView(
                args, chat, session.inbox.state.value, settingsStore.awaitLoaded(), diagnostics.shapeFor(observer, target),
            ) { ConversationHistoryReader(ToolOutputStore(context), id) { chat.messageNodes.flatMap { it.messages } } }
            refreshDiagnostics(session)
            // Archive reads may have suspended while the user revoked access.
            if (diagnostics.snapshotFor(observer, target)?.conversationId == id) view.toString() else denied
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
            val chat = session.committed.value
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
        val conversation = session.committed.value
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
            val scope = runCatching { session.committed.value.debugScopeKey(settingsStore.settingsFlow.value) }.getOrNull()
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
            settingsStore.selectAssistant(session.committed.value.assistantId)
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
        if (recovered !== bound) {
            val removed = diffRemovedReferences(bound, recovered)
            val token = runCatching { referenceCleanupStore.stageBeforeCommit(recovered.id, removed) }.getOrNull()
            try {
                conversationStore.write(bound, recovered, ConversationWriteReason.RECOVERY)
            } finally {
                referenceCleanupStore.releaseCommitStage(token)
            }
        }
        conversationRepo.reconcilePendingIndex(recovered.id.toString())
        if (referenceCleanupStore.hasPendingFor(recovered.id)) {
            reconcilePendingReferenceCleanups(scopeConversationId = recovered.id)
        }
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

    // ---- 发送消息 ----

    fun getInboxFlow(conversationId: Uuid): StateFlow<InboxState> =
        sessionManager.getInboxFlow(conversationId)

    /** 删除收件箱里的一项：用户输入连同只被它引用的附件一起删，通知直接丢弃 */
    fun removeInboxItem(conversationId: Uuid, itemId: Uuid) {
        (sessionManager.get(conversationId)?.inbox?.remove(itemId) as? QueuedMessage)
            ?.let {
                diagnostics.progress(it.debugRequestId, "withdrawn", DebugExecution.CANCELLED)
                cleanupQueuedAttachments(it)
            }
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
                referenceCleanupStore.recordAttachments(candidates)
            } catch (_: Exception) {
            }
            reconcilePendingReferenceCleanups()
        }
    }

    fun resumeInbox(conversationId: Uuid) {
        sessionManager.get(conversationId)?.inbox?.resume()
        dispatchInbox(conversationId)
    }

    fun sendMessage(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        answer: Boolean = true,
        debugRequestId: String? = null,
    ) {
        if (content.isEmptyInputMessage()) return
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            // 没有排队的用户输入时，新消息就是用户要继续的意思；等待中的通知跟着这一轮发出
            if (session.inbox.state.value.messages.isEmpty()) session.inbox.resume()
            session.inbox.enqueue(content, answer, debugRequestId = debugRequestId)
            diagnostics.progress(debugRequestId, "queued")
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
            check(!session.committed.value.isAwaitingToolApproval) {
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
        session.resetReplyId()
        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = queued.answer,
        ) {
            try {
                ensureInitialized(session)
                val settings = settingsStore.awaitLoaded()
                val receipt = queued.debugRequestId
                if (receipt != null && !diagnostics.beginQueued(receipt, session.id, session.committed.value.debugScopeKey(settings))) {
                    diagnostics.progress(receipt, "authorization_changed", DebugExecution.CANCELLED)
                    cleanupQueuedAttachments(queued)
                    return@launchGenerationJob
                }
                finishInterruptedPendingTools(session)
                val assistant = settings.getStoredAssistantOf(session.committed.value)
                val processedContent = queued.parts.replaceUserRegexes(assistant).markDebugSource(receipt)

                val previousIds = session.committed.value.currentMessages.mapTo(HashSet()) { it.id }
                // 等待中的通知存成用户消息之前的节点：写进回复的话，重新生成时就丢了。
                // 不回复时留在收件箱，这一轮结束后单独开一轮
                val notices = if (queued.answer) session.inbox.takeNotices() else emptyList()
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

                if (!queued.answer) diagnostics.progress(queued.debugRequestId, "added", DebugExecution.COMPLETED, persisted = true)
                val result = if (queued.answer) runTurn(session, debugRequestId = queued.debugRequestId) else null

                queued.reply?.completeWith(runCatching {
                    check(result != TurnResult.Failed) { context.getString(R.string.chat_page_voice_generation_failed) }
                    check((result as? TurnResult.Finished)?.reason !is AgentFinishReason.AwaitingApproval) {
                        context.getString(R.string.chat_page_voice_tool_approval)
                    }
                    session.committed.value.currentMessages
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
        session.resetReplyId()
        val job = launchGenerationJob(conversationId = conversationId) {
            try {
                // 通知来自已经开始过的会话；会话刚被删除时不能重新创建
                session.initialize(
                    load = { loadConversation(conversationId) },
                    create = { throw NotFoundException("Conversation not found") },
                )
                // 加载前不知道是否在等审批；审批后执行完工具，这一轮会自己取走通知
                if (session.committed.value.isAwaitingToolApproval) return@launchGenerationJob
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
    fun regenerateAtMessage(conversationId: Uuid, messageId: Uuid, debugRequestId: String? = null) {
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            val previousJob = session.getJob()
            val job = launchGenerationJob(conversationId = conversationId) {
                try {
                    previousJob?.join()
                    session.resetReplyId()
                    ensureInitialized(session)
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

                    _generationDoneFlow.emit(conversationId)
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
                        runTurn(session, resumeMessageId = messageId, debugRequestId = debugRequestId)
                        _generationDoneFlow.emit(conversationId)
                    } else {
                        diagnostics.progress(debugRequestId, "waiting_approval", DebugExecution.WAITING_APPROVAL, messageId, persisted = true)
                    }
                } catch (e: Exception) {
                    // Preparation/persistence can fail before runTurn owns the message.
                    session.update { conversation -> conversation.updateMessageById(messageId) { message ->
                        if (message.stopReason == AssistantStopReason.RUNNING) message.copy(stopReason =
                            if (e is CancellationException) AssistantStopReason.CANCELLED else AssistantStopReason.ERROR) else message
                    } }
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
                val args = part.inputAsJson() as? JsonObject
                val target = (args?.get("target") as? JsonPrimitive)?.contentOrNull.orEmpty()
                val proposal = try {
                    val selected = requireNotNull(diagnostics.snapshotFor(observerId, target))
                    withLoadedSession(selected.conversationId, createIfMissing = false) { session ->
                        val settings = settingsStore.awaitLoaded()
                        val current = session.committed.value
                        val command = parseDebugCommand(requireNotNull(args), current, settings)
                        val reason = if ("reason" in args) args.stringArg("reason") else ""
                        val scope = current.debugScopeKey(settings)
                        val (inbox, job) = synchronized(session) { session.inbox.state.value to session.jobToken }
                        val version = command.action.approvalVersion(current, inbox, job, settings, scope, command.preview)
                        refreshDiagnostics(session)
                        diagnostics.ensureProposal(
                            observerId, part.toolCallId, target, command.preview, reason, version, command.action, scope,
                        )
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
                    put("debug_reason", proposal?.reason.orEmpty())
                    put("debug_input", proposal?.preview.orEmpty())
                    put("debug_continuous", proposal?.leaseId != null)
                    if (proposal == null) put("debug_proposal_error", "invalid_or_expired")
                }
                changed = true
                if (proposal == null) part.copy(
                    metadata = metadata,
                    approvalState = ToolApprovalState.Denied("Invalid action, arguments, or target. Re-read debug_sessions/debug_read."),
                ) else part.copy(metadata = metadata)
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
        proposal: DebugActionProposal,
        options: DebugGrantOptions?,
        args: JsonObject,
    ): DebugDispatchResult {
        val id = proposal.targetId ?: return DebugDispatchResult.Rejected(DebugRequestStatus.UNKNOWN, "Unknown target")
        val action = proposal.action
        val request = proposal.requestId
        return withLoadedSession(id, createIfMissing = false) { target ->
            val settings = settingsStore.awaitLoaded()
            val current = target.committed.value
            val (inbox, job) = synchronized(target) { target.inbox.state.value to target.jobToken }
            val scope = current.debugScopeKey(settings)
            diagnostics.validateScope(id, scope)
            // Re-resolve attachment references, configuration and the effective preview. No IO under either lock.
            val version = withContext(Dispatchers.Default) {
                runCatching {
                    val latest = parseDebugCommand(args, current, settings)
                    require(latest.action == action && latest.preview == proposal.preview)
                    action.approvalVersion(current, inbox, job, settings, scope, latest.preview)
                }.getOrNull()
            }
            var permitted = true
            var stoppedJobs = emptyList<Job>()
            val dispatch = synchronized(target) {
                val live = target.committed.value
                val streaming = when (action) {
                    is ConversationAction.Send -> job != null && target.jobToken == job
                    is ConversationAction.EditQueued, is ConversationAction.RemoveQueued,
                    ConversationAction.ResumeQueue, ConversationAction.Stop -> true
                    else -> false
                }
                val unchanged = (live === current || streaming && live.debugScopeKey(settings) == scope) &&
                    (action is ConversationAction.Send || target.inbox.state.value === inbox) &&
                    (action != ConversationAction.Stop && action !is ConversationAction.Send || target.jobToken == job) &&
                    settingsStore.settingsFlow.value === settings
                dispatchApprovedDebugRequest(
                    proposal, live.id, diagnostics.isAuthorized(proposal.observerId, id), target.existsInDatabase,
                    modelAvailable = !action.requiresModel || settings.getChatModelOf(live) != null,
                    busy = action.blocked(live, target.isGenerating),
                    currentVersion = version.takeIf { unchanged },
                ) {
                    permitted = diagnostics.schedule(proposal, scope, options) {
                        when (action) {
                            ConversationAction.Stop -> stoppedJobs = stopJobs(target)
                            is ConversationAction.Immediate -> submit(id, action, request)
                            else -> Unit
                        }
                        diagnostics.updateRequest(request, DebugRequestStatus.ACCEPTED, request)
                    }
                }
            }
            if (!permitted) return@withLoadedSession DebugDispatchResult.Rejected(
                DebugRequestStatus.DENIED, "Expired, revoked, changed or over limit; do not retry automatically.",
            )
            if (dispatch == DebugDispatchResult.Accepted) {
                // No suspension between claiming the action and handing it to its normal business operation.
                // Never hold the diagnostics monitor during database writes, job joins or provider calls.
                try {
                    val result = when (action) {
                        ConversationAction.Stop -> {
                            stoppedJobs.forEach { it.join() }
                            ActionResult()
                        }
                        is ConversationAction.Immediate -> ActionResult()
                        else -> perform(id, action, request)
                    }
                    when (action) {
                        is ConversationAction.Send, is ConversationAction.Continue, is ConversationAction.Regenerate,
                        is ConversationAction.Compress -> Unit // The target job owns this receipt.
                        else -> diagnostics.progress(request, "completed", DebugExecution.COMPLETED,
                            result = result.debugResult(), persisted = action !is ConversationAction.Immediate &&
                                action != ConversationAction.Stop && action !is ConversationAction.Fork &&
                                (action as? ConversationAction.Context)?.command?.action != ContextAction.PREVIEW)
                    }
                } catch (e: CancellationException) {
                    diagnostics.progress(request, "cancelled", DebugExecution.CANCELLED)
                    throw e
                } catch (e: Exception) {
                    diagnostics.progress(request, "action_failed", DebugExecution.FAILED, error = e)
                    diagnostics.record(id, "action", "failed", requestId = request, error = e)
                }
                refreshDiagnostics(target)
            }
            dispatch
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
        val pending = session.committed.value.currentMessages.flatMap { it.getTools() }
            .singleOrNull { it.toolCallId == callId && it.isPending } ?: return false
        if (pending.toolName != DEBUG_ACTION_TOOL_NAME ||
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
            dispatchDebugRequest(proposal, options, pending.inputAsJson().jsonObject)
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
                        if (!session.committed.value.isAwaitingToolApproval) runTurn(session)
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
        if (session.isInitialized && session.committed.value.currentMessages
                .flatMap { it.getTools() }
                .any { it.toolCallId == toolCallId && it.toolName in debugExecutionTools }
        ) {
            // Neither generic nor remote tool approval may authorize cross-conversation actions.
            return
        }
        synchronized(session) {
            val previousJob = session.getJob()

            val hasOtherPendingTools = session.committed.value.currentMessages.any { message ->
                message.getTools().any { it.isPending && it.toolCallId != toolCallId }
            }

            val job = launchGenerationJob(
                conversationId = conversationId,
                keepAliveInBackground = !hasOtherPendingTools,
            ) {
                try {
                    afterPreviousGeneration(previousJob) {
                        ensureInitialized(session)
                        if (session.committed.value.currentMessages.any { message ->
                                message.getTools().any { it.toolCallId == toolCallId && it.toolName in debugExecutionTools }
                            }) return@afterPreviousGeneration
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
     * 所有实际模型请求统一经过 prepareStep；上下文维护不改变当前回复或重启循环。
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
        var active: ReplyTurn? = null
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
        session.resetReplyId(resumeMessageId)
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
            active = session.beginReply(turnToken, conversation, target.nodeId, target.continuedMessageId)
            val turn = requestFactory.createContext(settings, conversation) {
                ContextHistory.recall(session.committed.value, regenerateNodeId, session.replyMessageId.value)
            }
            val maintenance = SessionContext(
                session, turn, requestFactory, context.getString(R.string.chat_page_compressing),
                onPrepared = { step, budget, history ->
                    if (diagnostics.isTracked(conversationId)) {
                        diagnostics.publishShape(conversationId, step.debugShape(turnToken, budget, history))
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
            refreshDiagnostics(session, phase = "context_ready")
            senderName = if (turn.assistant.useAssistantAvatar) {
                turn.assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
            } else {
                turn.model.displayName
            }
            warnIfToolsUnavailable(turn, conversationId)

            var finishReason: AgentFinishReason? = null
            try {
                while (true) {
                    val reply = checkNotNull(active)
                    val replyNodeId = reply.nodeId
                    var answeredAutomatically = false
                    val (request, hooks) = requestFactory.createAgent(
                        turn = turn,
                        messages = target.history,
                        processingStatus = session.processingStatus,
                        takePendingParts = session.inbox::takeNotices,
                        // A delegated turn cannot follow a second chat's grants, even for reads.
                        excludedToolNames = if (debugRequestId == null) emptySet() else allDebugTools,
                        prepareContext = maintenance::prepare,
                    )
                    // [FORK-MERGE-POLICY: CHECKPOINTS] Keep synchronous durableHooks + single runAgent collector below;
                    // drop upstream's flowOn collector & 30s saveTurnCheckpoint (never leave two runAgent loops).
                    // No buffered flowOn between a preview and a persistence barrier: by the time
                    // onCheckpoint runs, collect has published that exact MessageUpdated as a preview.
                    val durableHooks = object : me.rerere.ai.agent.AgentHooks by hooks {
                        override fun onProgress(progress: AgentProgress) {
                            if (!diagnostics.isTracked(conversationId) && debugRequestId == null) return
                            stage = progress.name.lowercase()
                            diagnostics.progress(debugRequestId, stage)
                            diagnostics.record(conversationId, "agent", stage, turnToken, debugRequestId)
                            refreshDiagnostics(session, stage)
                        }

                        override suspend fun onCheckpoint(message: UIMessage) {
                            session.checkpoint(reply, message, maintenance::onDurableStep)
                        }
                    }
                    withContext(Dispatchers.IO) {
                        runAgent(request, durableHooks).collect { event ->
                            when (event) {
                                is AgentEvent.MessageUpdated -> {
                                    // 生成过程中只有网络重试的提示会留着，收到新内容说明重试已经成功
                                    session.processingStatus.value = null
                                    session.showPreview(reply, event.message)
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
                                        request.tools.any { it.name == DEBUG_ACTION_TOOL_NAME }
                                    val visibleMessage = if (register) {
                                        val existingCalls = request.messages.lastOrNull()?.getTools().orEmpty()
                                            .mapTo(mutableSetOf()) { it.toolCallId }
                                        registerDebugProposals(conversationId, event.message, existingCalls)
                                    } else event.message
                                    session.commitReply(reply, visibleMessage)
                                    // Only newly registered local proposals can have a lease. Never replay persisted cards.
                                    if (register) {
                                        answeredAutomatically = visibleMessage != event.message && visibleMessage.getTools().none { it.isPending }
                                        for (tool in visibleMessage.getTools()) {
                                            if (!tool.isPending || tool.toolName != DEBUG_ACTION_TOOL_NAME ||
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
                    if (answeredAutomatically && !session.committed.value.isAwaitingToolApproval) {
                        // Continue in the same task; the agent consumes the saved Answered result, never executes the tool.
                        val latest = session.committed.value
                        val index = latest.messageNodes.indexOfFirst { it.id == replyNodeId }
                        check(index >= 0 && latest.messageNodes[index].currentMessage.id == generatedReplyId)
                        target = ReplyTarget(latest.currentMessages.take(index + 1), replyNodeId)
                        active = session.beginReply(turnToken, latest, replyNodeId, target.continuedMessageId)
                        finishReason = null
                        continue
                    }
                    break
                }
            } catch (e: Throwable) {
                val reason = if (e is CancellationException) AssistantStopReason.CANCELLED else AssistantStopReason.ERROR
                session.interruptReply(checkNotNull(active), reason)
                throw e
            } finally {
                withContext(NonCancellable) {
                    session.processingStatus.value = null
                    // 可能被取消了，或者意外结束，兜底保存
                    val finished = session.finishGeneration(checkNotNull(active))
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
            val reply = if (debugRequestId != null && replyId != null) {
                session.committed.value.getMessageNodeByMessageId(replyId)?.currentMessage
                    ?.takeIf { it.id == replyId && it.role == MessageRole.ASSISTANT }?.toText()
            } else null
            diagnostics.record(conversationId, "turn", reason.debugStage(), turnToken, debugRequestId)
            diagnostics.progress(debugRequestId, reason.debugStage(), execution, replyId, reply, persisted = true)
            // 等待审批时这一轮还没结束，标题、建议和记忆整理等审批之后再做
            if (reason == AgentFinishReason.StepLimitReached || reason == AgentFinishReason.Truncated) session.inbox.pause()
            if (reason == AgentFinishReason.Completed) {
                sessionManager.launchWithSession(conversationId) { generateTitle(conversationId) }
                sessionManager.launchWithSession(conversationId) { generateSuggestion(conversationId) }
                if (turn.assistant.enableMemory) memoryConsolidationScheduler.onTurnFinished(session.committed.value)
            }
            return TurnResult.Finished(reason)
        } catch (e: CancellationException) {
            diagnostics.record(conversationId, stage, "cancelled", turnToken, debugRequestId)
            diagnostics.progress(debugRequestId, stage, DebugExecution.CANCELLED)
            withContext(NonCancellable) { session.persistInterruption(active, resumeMessageId, AssistantStopReason.CANCELLED) }
            appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))
            throw e
        } catch (e: InvalidMcpServerNamesException) {
            diagnostics.record(conversationId, stage, "context_failed", turnToken, debugRequestId, error = e)
            diagnostics.progress(debugRequestId, stage, DebugExecution.FAILED, error = e)
            session.persistInterruption(active, resumeMessageId, AssistantStopReason.ERROR)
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
            session.persistInterruption(active, resumeMessageId, AssistantStopReason.ERROR)
            val target = session.committed.value.messageNodes.lastOrNull()?.currentMessage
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
            session.persistInterruption(active, resumeMessageId, AssistantStopReason.ERROR)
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
    private suspend fun ConversationSession.persistInterruption(
        turn: ReplyTurn?, resumeId: Uuid?, reason: AssistantStopReason,
    ) {
        if (turn != null) {
            if (interruptReply(turn, reason)) finishGeneration(turn)
        } else if (resumeId != null) {
            // A prepared breakpoint may already be durable before settings become available.
            tryUpdate { latest ->
                val tail = latest.messageNodes.lastOrNull() ?: return@tryUpdate null
                val message = tail.currentMessage
                if (message.id != resumeId || message.stopReason != AssistantStopReason.RUNNING) return@tryUpdate null
                latest.upsertMessage(tail.id, message.interruptedReply(message, reason))
            }?.let { flush() }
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
            val conversation = session.committed.value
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
                val suggestions = metaGenerator.generateSuggestions(settings, session.committed.value)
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
     * [keepRecentMessages] 为 0 时压缩所有已完成的消息；
     * 大于 0 时最近的这些消息不参与压缩、留在检查点之后，对话已经超出模型上下文、整段发不出去时用来缩小压缩请求。
     */
    suspend fun compressConversation(
        conversationId: Uuid,
        additionalPrompt: String,
        keepRecentMessages: Int = 0,
        debugRequestId: String? = null,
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
                ) { result ->
                    val error = result.exceptionOrNull()
                    val outcome = when (error) {
                        null -> DebugExecution.COMPLETED
                        is CancellationException -> DebugExecution.CANCELLED
                        else -> DebugExecution.FAILED
                    }
                    diagnostics.progress(debugRequestId, "compress", outcome, persisted = result.isSuccess, error = error)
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
     * 保留最近 [keepRecentMessages] 条消息里的附件不动。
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
            val conversation = session.committed.value
            val nodes = conversation.messageNodes
            val active = ContextHistory(conversation).active.mapTo(mutableSetOf()) { it.id }
            val window = nodes.filter { it.currentMessage.id in active }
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
            val conversation = session.committed.value
            val provider = settings.getChatModelOf(conversation)?.findProvider(settings.providers)
            val history = ContextHistory(conversation)
            val result = history.manualTrim(provider, keepRecentMessages)
            check(result !== history) { context.getString(R.string.chat_trim_history_nothing) }
            session.commitContext(history, result.state, requireIdle = true)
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
        onResult: (Result<Unit>) -> Unit,
    ): Job {
        // 成功回调之后、任务结束之前被取消的话完成回调还会再报一次取消，只认第一次
        val delivered = AtomicBoolean(false)
        val deliver = { result: Result<Unit> -> if (delivered.compareAndSet(false, true)) onResult(result) }
        val job = launchGenerationJob(conversationId = session.id, activity = SessionActivity.Compressing) {
            session.processingStatus.value = context.getString(R.string.chat_page_compressing)
            try {
                val turn = requestFactory.createContext(settingsStore.awaitLoaded(), session.committed.value, forCompression = true)
                SessionContext(session, turn, requestFactory, context.getString(R.string.chat_page_compressing))
                    .compact(keepRecentMessages, additionalPrompt)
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

    suspend fun manageContext(conversationId: Uuid, command: ContextCommand): ContextResponse = withContext(Dispatchers.Default) {
        withLoadedSession(conversationId, createIfMissing = false) { session ->
            val conversation = session.committed.value
            val history = ContextHistory(conversation)
            val message = history.target(command)
            if (command.action == ContextAction.READ) {
                require(command.index >= 0)
                val reader = ConversationHistoryReader(ToolOutputStore(context), conversationId) { history.branch }
                val page = reader.read(partRef(message.id, command.index), command.offset)
                return@withLoadedSession ContextResponse(page.content, nextOffset =
                    if (page.hasMore) page.offset + page.content.length else null)
            }
            check(session.getJob() == null) { "生成中，请稍后再操作" }
            val settings = settingsStore.awaitLoaded()
            if (command.action == ContextAction.PREVIEW) {
                val (messages, prompt) = history.summarySource(command)
                val turn = requestFactory.createContext(settings, conversation, forCompression = true)
                val text = requestFactory.generateCompressionSummary(turn, messages, prompt)
                check(history.matches(session.committed.value)) { "预览期间会话已变化" }
                return@withLoadedSession ContextResponse(text, estimateText(text).toInt())
            }
            val provider = settings.getChatModelOf(conversation)?.findProvider(settings.providers)
            val next = history.applyCommand(command, provider)
            session.commitContext(history, next.state, requireIdle = true)
            ContextResponse()
        }
    }

    suspend fun updateContextPolicy(conversationId: Uuid, policy: ConversationContextPolicy) {
        withLoadedSession(conversationId) { session ->
            session.update { it.copy(contextState = it.contextState.copy(policy = policy)) }
            session.flush()
        }
    }

    suspend fun reviseCheckpoint(conversationId: Uuid, id: Uuid, text: String?, version: String) {
        withLoadedSession(conversationId) { session ->
            val history = ContextHistory(session.committed.value)
            require(history.branchVersion == version && history.checkpoints.any { it.id == id }) { "交接版本已失效" }
            session.commitContext(history, history.state.revise(id, text), requireIdle = true)
        }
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
            val conversation = session.committed.value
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
            val conversation = session.committed.value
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
        return sessionManager.snapshot().any { it.isGenerating && it.committed.value.folderId == folderId }
    }

    /**
     * 删除文件夹（folder_id 归属会被清空，会话本身保留）。
     * 已加载的会话先改内存再删库，之后落库不会写回已删除的文件夹。
     */
    suspend fun deleteFolder(folderId: Uuid) {
        sessionManager.snapshot()
            .filter { it.isInitialized && it.committed.value.folderId == folderId }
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
        val discardedQueueUrls = collectAndDiscardQueuedMessages(session)
        session.replace(newConversation(conversationId), existsInDatabase = false) { previous ->
            val stored = conversationRepo.getConversationById(conversationId)
            val candidateUrls = stored?.attachmentUrls().orEmpty() +
                previous?.attachmentUrls().orEmpty() +
                discardedDraftUrls +
                discardedQueueUrls
            val candidateArchives = stored?.toolArchiveIds().orEmpty() +
                previous?.toolArchiveIds().orEmpty()
            val token = runCatching {
                referenceCleanupStore.stageConversationDeletion(conversationId, candidateUrls, candidateArchives)
            }.getOrNull()
            try {
                if (stored != null) conversationRepo.deleteConversationRecord(stored)
            } finally {
                referenceCleanupStore.releaseCommitStage(token)
            }
        }
        sessionManager.removeIfIdle(session)
        // [FORK-MERGE-POLICY: DRAFTS & HOST-SHELL] ChatDraftManager.discard above notifies active ChatVM via onDiscarded;
        // also clear conversation-scoped host shell approvals here.
        withContext(Dispatchers.IO) {
            try {
                reconcilePendingReferenceCleanups(scopeConversationId = conversationId)
            } catch (_: Exception) {
            }
        }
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
            .filter { it.isInitialized && it.committed.value.assistantId == assistantId }
            .map { it.id }
        (persisted + loaded).distinct().forEach { deleteConversation(it) }
    }

    private fun collectAndDiscardQueuedMessages(session: ConversationSession): Set<String> {
        session.inbox.pause()
        val urls = LinkedHashSet<String>()
        session.inbox.state.value.messages.forEach { queued ->
            (session.inbox.remove(queued.id) as? QueuedMessage)?.let { removed ->
                urls.addAll(removed.parts.localFileUrls())
            }
        }
        session.inbox.takeNotices()
        return urls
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
        val (source, pin) = withLoadedSession(conversationId) { session ->
            val current = session.committed.value
            if (current.getMessageNodeByMessageId(messageId) == null) {
                throw NotFoundException("Message not found")
            }
            val forkPin = InFlightForkPin(current.id, current.attachmentUrls())
            synchronized(inFlightForkLock) { inFlightForks.add(forkPin) }
            current to forkPin
        }
        val copiedUploadUrls = LinkedHashSet<String>()
        var forkId: Uuid? = null
        try {
            val existingTitles = conversationRepo.getTitlesOfAssistant(source.assistantId)
            val fork = source.fork(messageId, existingTitles, copyFile = { url ->
                copyChatFile(url).also { copied ->
                    if (copied != url) copiedUploadUrls.add(copied)
                }
            }) ?: throw NotFoundException("Message not found")
            forkId = fork.id
            // 新会话直接落库，打开时再从数据库加载
            val forkConversation = conversationStore.prepareWrite()(fork)
            conversationRepo.insertFork(source.id, forkConversation)
            memoryConsolidationScheduler.onConversationForked(forkConversation)
            return forkConversation
        } catch (e: Throwable) {
            if (copiedUploadUrls.isNotEmpty()) {
                withContext(NonCancellable) {
                    val persisted = forkId != null &&
                        runCatching { conversationRepo.existsConversationById(forkId) }.getOrDefault(true)
                    if (!persisted) cleanupUnreferencedAttachmentUrls(copiedUploadUrls)
                }
            }
            throw e
        } finally {
            synchronized(inFlightForkLock) { inFlightForks.remove(pin) }
        }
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

    private fun stopJobs(session: ConversationSession): List<Job> = synchronized(session) {
        session.inbox.pause()
        session.cancelJobs()
    }

    // 不清理会话缓存
    suspend fun stopGeneration(conversationId: Uuid) {
        val session = sessionManager.get(conversationId) ?: return
        val jobs = stopJobs(session)
        if (jobs.isEmpty()) {
            refreshDiagnostics(session)
            return
        }
        jobs.forEach { it.join() }
        // runTurn marks its own reply and flushes before releasing the job. Never mutate
        // the current tail here: a new turn could have started while joining the old job(s).
    }
}
