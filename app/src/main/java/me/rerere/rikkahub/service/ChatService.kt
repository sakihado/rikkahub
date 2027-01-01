package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.data.ai.dataAccess
import me.rerere.rikkahub.data.files.AttachmentCopies
import kotlinx.coroutines.NonCancellable
import androidx.core.net.toUri
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.LocalOptions
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.ai.localOptions
import me.rerere.rikkahub.data.ai.localProblem
import android.app.Application
import me.rerere.rikkahub.data.model.AcpConfig
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.service.acp.AcpPermission
import me.rerere.rikkahub.service.acp.AcpTurnHost
import me.rerere.rikkahub.service.acp.acpTarget
import java.util.Locale
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.historyEstimate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.subagent.SourceSelection
import me.rerere.rikkahub.data.ai.subagent.SourceLine
import me.rerere.rikkahub.data.ai.subagent.readPreview
import me.rerere.rikkahub.data.ai.subagent.subagentTask
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ConversationMetaGenerator
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.data.model.ToolPartEditException
import me.rerere.rikkahub.data.model.editMessage
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.data.model.withGoogleThoughtSignaturesIgnored
import me.rerere.rikkahub.data.model.withTranslation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.ProjectRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.hostshell.HostPrivilegeManager
import me.rerere.rikkahub.hostshell.ShellApprovalStore

internal class ChatService(
    private val context: Application,
    private val appScope: AppScope,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val requestFactory: ChatRequestFactory,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
    private val translationHandler: TranslationHandler,
    private val metaGenerator: ConversationMetaGenerator,
    favorites: FavoriteRepository,
    filesManager: FilesManager,
    private val projectRepository: ProjectRepository,
    private val backgroundShellManager: BackgroundShellManager,
    // [FORK-MERGE-POLICY: DRAFTS & HOST-SHELL] Keep ChatDraftManager + HostShell deps; omit upstream ChatDraftStore.
    private val chatDraftManager: ChatDraftManager,
    hostPrivilegeManager: HostPrivilegeManager? = null,
    private val shellApprovalStore: ShellApprovalStore? = null,
    private val diagnostics: ChatDiagnostics,
    private val workspaceRepository: WorkspaceRepository? = null,
    private val copies: AttachmentCopies = AttachmentCopies(),
) : ChatControls {

    private val conversationStore: DatabaseConversationStore = DatabaseConversationStore(
        context = context,
        appScope = appScope,
        conversationRepo = conversationRepo,
        copies = copies,
        settingsUrls = settingsStore::attachmentReferences,
        memoryUrls = ::liveAttachmentUrls,
        archiveState = ::liveArchiveState,
        deleteUpload = filesManager::deleteUploadedFile,
        copyUpload = { url -> filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()?.toString() ?: url },
    )

    private fun liveAttachmentUrls() = sessionManager.snapshot().flatMapTo(LinkedHashSet()) { it.liveAttachmentUrls() } +
        chatDraftManager.allReferencedLocalFileUrls()

    private fun liveArchiveState(id: Uuid, flushing: Uuid?): LiveArchiveState {
        val session = sessionManager.get(id)
        return LiveArchiveState(id != flushing && session?.isGenerating == true,
            session?.committed?.value?.toolArchiveIds().orEmpty())
    }

    internal suspend fun reconcilePendingReferenceCleanups() = conversationStore.reconcilePendingReferenceCleanups()

    private val sessionManager: ConversationSessionManager = ConversationSessionManager(
        scope = appScope,
        store = conversationStore,
        configuration = ConversationConfigurationSource {
            val snapshot = settingsStore.awaitLoaded()
            return@ConversationConfigurationSource { it.bindConfig(snapshot) }
        },
        createInitialConversation = { id ->
            Conversation.ofId(id, assistantId = settingsStore.settingsFlow.value.getCurrentAssistant().id)
        },
        onGenerationFinished = ::onSessionGenerationFinished,
        onSessionRemoved = { id -> postTurnCoordinator.onSessionRemoved(id) },
        onHistoryChange = { before, after -> collaboration.historyChanged(before, after) },
    )

    internal val nodeFavorites = ConversationFavorites(sessionManager, favorites)

    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    override val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    override fun addError(
        error: Throwable,
        conversationId: Uuid?,
        title: String?,
        solution: ChatErrorSolution?,
    ) {
        if (error is CancellationException) return
        _errors.update { it + ChatError(error, title, conversationId, solution) }
    }

    override fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    override fun clearAllErrors() {
        _errors.value = emptyList()
    }

    private val _generationDoneFlow = MutableSharedFlow<Uuid>()
    override val generationDoneFlow: SharedFlow<Uuid> = _generationDoneFlow.asSharedFlow()

    private val postTurnCoordinator = PostTurnCoordinator(
        scope = appScope,
        host = ServicePostTurnHost(
            context = context,
            settingsStore = settingsStore,
            conversationRepo = conversationRepo,
            metaGenerator = metaGenerator,
            translationHandler = translationHandler,
            memoryConsolidationScheduler = memoryConsolidationScheduler,
            sessionManager = sessionManager,
            ensureSessionInitialized = ::ensureInitialized,
            onLoadedSession = { id, block -> withLoadedSession(id, block = block) },
            addError = { err, convId, title, solution -> addError(err, convId, title, solution) },
        ),
    )

    private val contextController = ConversationContextController(
        context = context,
        settingsStore = settingsStore,
        requestFactory = requestFactory,
        diagnostics = diagnostics,
        launchCompressingJob = { id, block ->
            launchGenerationJob(conversationId = id, activity = SessionActivity.Compressing, block = block)
        },
        onRefreshDiagnostics = ::refreshDiagnostics,
        onCompressionError = { id, error ->
            addError(error, id, title = context.getString(R.string.error_title_compress_conversation))
        },
    )

    private val metadataController = ConversationMetadataController(
        settingsStore = settingsStore,
        conversationRepo = conversationRepo,
        projectRepository = projectRepository,
        hostPrivilegeManager = hostPrivilegeManager,
        workspaceRepository = workspaceRepository,
        revoke = ::revokeCapabilities,
        sessionManager = sessionManager,
        withLoadedSession = { id, createIfMissing, block ->
            withLoadedSession(id, createIfMissing = createIfMissing, block = block)
        },
    )

    // The local confirmation port is deliberately absent from ConversationFacade.
    override val collaboration: SessionCollaboration = SessionCollaboration(
        sessions = sessionManager,
        loadExisting = { initializeSession(it, createIfMissing = false) },
        resources = { settingsStore.settingsFlow.value.localResources(it) },
        workspace = { chat ->
            val options = requestFactory.options(settingsStore.settingsFlow.value.localOptions(chat), chat, false)
            val key = options.environment.workspaceKey?.takeIf { options.environment.workspaceReady }
            if (key == null) null else workspaceRepository?.getById(options.selected.workspaceId.toString())
                ?.collaborationWorkspace()?.takeIf { it.key == key }
        },
        launchJob = { id, block -> launchGenerationJob(id, block = block) },
        runReceived = { session, committed, pendingStart ->
            try {
                turnCoordinator.runTurn(session, firstSend = committed.config?.pendingFirstSend == true,
                    confirmed = committed, pendingStart = pendingStart)
                _generationDoneFlow.emit(session.id)
            } catch (error: Exception) {
                turnCoordinator.reportFailure(session, error, R.string.error_title_generation)
            }
        },
    )

    private val turnCoordinator: ConversationTurnCoordinator = ConversationTurnCoordinator(
        context = context,
        appEventBus = appEventBus,
        settingsStore = settingsStore,
        requestFactory = requestFactory,
        sessionManager = sessionManager,
        conversationStore = conversationStore,
        turnEngine = TurnEngine(collaboration::settled),
        collaboration = collaboration,
        acp = AcpTurnHost { workspaceRepository.acpTarget(it) },
        diagnostics = diagnostics,
        postTurnCoordinator = postTurnCoordinator,
        turnApprovalHandler = { observerId ->
            crossSessionCoordinator.turnApprovalHandler(observerId)
        },
        refreshDiagnostics = ::refreshDiagnostics,
        ensureInitialized = ::ensureInitialized,
        launchGenerationJob = { id, keepAlive, block ->
            launchGenerationJob(conversationId = id, keepAliveInBackground = keepAlive, block = block)
        },
        emitGenerationDone = { id -> _generationDoneFlow.emit(id) },
        addError = { error, convId, title, failure ->
            if (error !is CancellationException) _errors.update { it + ChatError(error, title, convId, failure = failure) }
        },
        clearResumeErrors = { convId, msgId ->
            _errors.update { errors -> errors.filterNot { it.conversationId == convId && it.terminal?.candidate == msgId } }
        },
    )

    fun cleanup() = runCatching {
        collaboration.clear()
        sessionManager.cleanup()
    }

    init {
        chatDraftManager.setConversationOwnerCheck(::canAttachDraft)
        chatDraftManager.setOrphanAttachmentHandler(conversationStore::cleanupUnreferencedAttachmentUrls)
        appScope.launch(Dispatchers.IO) {
            try {
                chatDraftManager.migrateLegacy { id, preset ->
                    sessionManager.withSession(id) { session ->
                        session.initialize(
                            create = {
                                // A deleted preset remains an unresolved reference. Never adopt the current one.
                                Conversation.ofId(id, preset).bindConfig(settingsStore.awaitLoaded())
                            },
                        )
                        val chat = session.committed.value
                        if (chat.assistantId != preset || chat.messageNodes.isNotEmpty()) return@withSession false
                        session.retainDraft()
                        true
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ChatDraft", "Legacy draft not imported; original retained", e)
            }
        }
        settingsStore.onAttachmentsRemoved = conversationStore::cleanupUnreferencedAttachmentUrls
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
        // 停止自行暂停；删除或首发前撤回单项交付也不是生成故障。不能在这里误停后续收件。
        if (cause != null && cause !is CancellationException) session.inbox.pause()
        if (session.committed.value.isAwaitingToolApproval) {
            session.inbox.failReplyWaiters(context.getString(R.string.chat_page_voice_tool_approval))
        }
        appScope.launch {
            dispatchInbox(session.id)
        }
    }

    override fun addConversationReference(conversationId: Uuid) {
        sessionManager.acquire(conversationId)
    }

    override fun removeConversationReference(conversationId: Uuid) {
        sessionManager.release(conversationId)
    }

    override fun observeCommitted(conversationId: Uuid): StateFlow<Conversation> =
        sessionManager.observeCommitted(conversationId)

    override fun observePreview(conversationId: Uuid): StateFlow<TurnPreview?> =
        sessionManager.observePreview(conversationId)

    override fun observeDisplay(conversationId: Uuid): Flow<ConversationDisplay> =
        sessionManager.observeDisplay(conversationId)

    override fun observeSubagentTask(conversationId: Uuid, parentId: Uuid, partIndex: Int) =
        sessionManager.observeSubagentTask(conversationId, parentId, partIndex)

    override fun stopSubagent(conversationId: Uuid, parentId: Uuid, runId: Uuid) =
        sessionManager.stopSubagent(conversationId, parentId, runId)

    override suspend fun previewSubagentSource(conversationId: Uuid, selection: SourceSelection): List<SourceLine>? {
        val repository = workspaceRepository ?: return null
        val session = sessionManager.get(conversationId) ?: return null
        return selection.readPreview(
            current = current@{
                if (sessionManager.get(conversationId) !== session) return@current null
                val conversation = session.committed.value
                if (conversation.config?.acp != null) return@current null
                val reply = conversation.messageNodes.lastOrNull { it.currentMessage.id == selection.parent }
                    ?.currentMessage ?: return@current null
                val task = reply.subagentTask(selection.part) ?: return@current null
                if (conversation.config?.let { it.localProblem == null } != true) return@current null
                task to (conversation.config?.workspaceId ?: return@current null)
            },
            load = repository::getById,
            read = repository::readDiscoveredText,
        )
    }

    override fun observeStream(conversationId: Uuid) =
        sessionManager.observeStream(conversationId, errors, settingsStore.settingsFlow, ::ensureInitialized)

    override suspend fun getConversation(conversationId: Uuid): Conversation? =
        sessionManager.readCommitted(conversationId) {
            // The recovery loader may write a repaired row. Only initialize() may do that.
            conversationRepo.getConversationById(conversationId)?.bindConfig(settingsStore.awaitLoaded())
        }

    private val crossSessionCoordinator = CrossSessionCoordinator(
        scope = appScope,
        diagnostics = diagnostics,
        host = object : CrossSessionHost {
            override val resourceChanges = settingsStore.settingsFlow.map { Unit }
            override val requestMeter get() = requestFactory.requestMeter
            override fun resources(chat: Conversation) = settingsStore.settingsFlow.value.localResources(chat)
            override fun picker(chat: Conversation) = settingsStore.settingsFlow.value.localOptions(chat)
            override suspend fun options(chat: Conversation, switchable: Boolean, inputs: LocalOptions) =
                requestFactory.options(inputs, chat, switchable)
            override fun getOrCreateSession(conversationId: Uuid) = sessionManager.getOrCreate(conversationId)
            override suspend fun <T> withSession(
                conversationId: Uuid,
                block: suspend (ConversationSession) -> T,
            ): T = sessionManager.withSession(conversationId, block)

            override suspend fun <T> withLoadedSession(
                conversationId: Uuid,
                createIfMissing: Boolean,
                block: suspend (ConversationSession) -> T,
            ): T = this@ChatService.withLoadedSession(conversationId, createIfMissing = createIfMissing, block = block)

            override suspend fun ensureInitialized(session: ConversationSession) =
                this@ChatService.ensureInitialized(session)

            override suspend fun getConversation(conversationId: Uuid) =
                this@ChatService.getConversation(conversationId)

            override fun createHistoryReader(
                conversationId: Uuid,
                messages: () -> List<UIMessage>,
            ): ConversationHistoryReader =
                ConversationHistoryReader(ToolOutputStore(context), conversationId, messages)

            override suspend fun writeWorkspaceDebugFile(
                workspaceId: String,
                fileName: String,
                content: String,
            ): String? = workspaceRepository?.writeLocalDebugFile(workspaceId, ".debug/$fileName", content)

            override fun launchObserverJob(observerId: Uuid, block: suspend () -> Unit): Job =
                launchGenerationJob(observerId, block = block)

            override suspend fun continueObserverTurn(session: ConversationSession, claim: ReplyClaim) {
                turnCoordinator.runTurn(session, claim = claim)
            }

            override suspend fun emitObserverTurnDone(observerId: Uuid) {
                _generationDoneFlow.emit(observerId)
            }

            override suspend fun reportObserverApprovalFailure(session: ConversationSession, error: Exception) {
                turnCoordinator.reportFailure(session, error, R.string.error_title_tool_approval)
            }

            override fun stopTargetJobs(target: ConversationSession): List<Job> = target.stop()

            override fun submitTargetAction(id: Uuid, action: ConversationAction.Immediate, requestId: String) =
                submit(id, action, DiagnosticDispatch(requestId))

            override suspend fun performTargetAction(
                id: Uuid,
                action: ConversationAction,
                requestId: String,
            ): ActionResult = perform(id, action, DiagnosticDispatch(requestId))
        },
    )

    override fun observeDebugLeases(observer: Uuid) = crossSessionCoordinator.debugLeases.map { all ->
        all.filterKeys { it.first == observer }.mapKeys { it.key.second }
    }

    override fun collaborationDirectory() = conversationRepo.observeDirectory()

    override suspend fun assignmentReceipts(calls: Set<Uuid>) = conversationRepo.assignmentReceipts(calls)

    override suspend fun reportReceipts(orders: Set<InputOrigin.Assignment>) = conversationRepo.reportReceipts(orders)

    override suspend fun collaborationPeer(id: Uuid, candidate: Uuid?): CollaborationPeer? {
        val chat = getConversation(id) ?: return null
        return CollaborationPeer(id, candidate?.let { chat.getMessageNodeByMessageId(it)?.id })
    }

    override suspend fun diagnosticCandidates(observer: Uuid) = conversationRepo.diagnosticCandidates(observer)

    override suspend fun authorizeDiagnostics(observerId: Uuid, targetId: Uuid): String? =
        crossSessionCoordinator.authorizeDiagnostics(observerId, targetId)

    internal suspend fun readDebug(observer: Uuid, args: JsonObject): String =
        crossSessionCoordinator.readDebug(observer, args)

    override suspend fun prepareDebugGrant(observer: Uuid, target: Uuid): DebugGrantTarget? =
        crossSessionCoordinator.prepareDebugGrant(observer, target)

    override suspend fun startContinuous(
        observer: Uuid,
        confirmed: DebugGrantTarget,
        options: DebugGrantOptions,
    ): Boolean = crossSessionCoordinator.startContinuous(observer, confirmed, options)

    override fun stopContinuous(observer: Uuid, target: Uuid) =
        crossSessionCoordinator.stopContinuous(observer, target)

    override fun revokeDiagnostics(observerId: Uuid, targetId: Uuid) =
        crossSessionCoordinator.revokeDiagnostics(observerId, targetId)

    fun isDiagnosticsAuthorized(observerId: Uuid, targetId: Uuid): Boolean =
        crossSessionCoordinator.isDiagnosticsAuthorized(observerId, targetId)

    override fun diagnosticTargets(observerId: Uuid): List<DebugTargetSnapshot> =
        crossSessionCoordinator.diagnosticTargets(observerId)

    private fun refreshDiagnostics(session: ConversationSession, phase: String? = null) =
        crossSessionCoordinator.refreshDiagnostics(session, phase)

    override fun observeExecution(conversationId: Uuid): Flow<RunningExecution?> =
        sessionManager.observeExecution(conversationId)

    override fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> =
        sessionManager.getProcessingStatusFlow(conversationId)

    override fun getLiveSupplementStepFlow(conversationId: Uuid): StateFlow<LiveSupplementStep?> =
        sessionManager.getLiveSupplementStepFlow(conversationId)

    override fun getReplyMessageIdFlow(conversationId: Uuid): StateFlow<Uuid?> =
        sessionManager.getReplyMessageIdFlow(conversationId)

    override fun getGenerationFailureFlow(conversationId: Uuid): StateFlow<ExecutionFailure?> =
        sessionManager.getGenerationFailureFlow(conversationId)

    override suspend fun historyEstimate(id: Uuid) = withContext(Dispatchers.IO) {
        withLoadedSession(id) { session ->
            session.committed.value.historyEstimate(settingsStore.awaitLoaded(), requestFactory.requestMeter)
        }
    }

    override fun observeRunningIds() = sessionManager.observeRunningIds()

    /** Take a session reference before the page releases its own. Never recreate a deleted draft. */
    override fun canAttachDraft(id: Uuid) = sessionManager.get(id)?.deleted == false

    override fun retainDraft(id: Uuid) {
        val session = sessionManager.get(id)?.takeIf { it.isInitialized && !it.existsInDatabase } ?: return
        val incarnation = session.incarnation
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            sessionManager.withSession(id) { active ->
                if (active !== session) return@withSession
                try {
                    active.retainDraft(incarnation)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    addError(e, id)
                }
            }
        }
    }

    private fun launchGenerationJob(
        conversationId: Uuid,
        keepAliveInBackground: Boolean = true,
        activity: SessionActivity = SessionActivity.Generating,
        block: suspend () -> Unit,
    ): Job {
        if (!keepAliveInBackground) return appScope.launch(start = CoroutineStart.LAZY) { block() }

        return appScope.launch(start = CoroutineStart.LAZY) {
            val generationId = sessionManager.get(conversationId)?.executionIdFor(checkNotNull(coroutineContext[Job]))
                ?: return@launch block()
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

    override suspend fun initialize(conversationId: Uuid, assistantId: Uuid?, projectId: Uuid?) {
        withLoadedSession(conversationId, newConversationAssistantId = assistantId, projectId = projectId) {}
    }

    private suspend fun ensureInitialized(session: ConversationSession) = initializeSession(session)

    private suspend fun initializeSession(
        session: ConversationSession,
        createIfMissing: Boolean = true,
        newConversationAssistantId: Uuid? = null,
        projectId: Uuid? = null,
    ) {
        val conversationId = session.id
        session.initialize(
            create = {
                if (!createIfMissing) throw ConversationRejected.Missing("Conversation not found")
                // Only an actual creation consumes defaults. Reopening history and SSE are read-only.
                val project = projectId?.let { projectRepository.getById(it) }
                val draft = settingsStore.awaitLoaded().newConversation(conversationId, newConversationAssistantId, project)
                if (newConversationAssistantId == draft.assistantId &&
                    settingsStore.settingsFlow.value.assistantId != draft.assistantId
                ) {
                    settingsStore.selectAssistant(draft.assistantId)
                }
                draft
            },
        )
    }

    private suspend fun <T> withLoadedSession(
        conversationId: Uuid,
        createIfMissing: Boolean = true,
        newConversationAssistantId: Uuid? = null,
        projectId: Uuid? = null,
        block: suspend (ConversationSession) -> T,
    ): T = sessionManager.withSession(conversationId) { session ->
        initializeSession(session, createIfMissing, newConversationAssistantId, projectId)
        block(session).also { if (!session.isGenerating) refreshDiagnostics(session) }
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

    override fun submit(id: Uuid, action: ConversationAction.Control) = submit(id, action, null)

    private fun submit(id: Uuid, action: ConversationAction.Immediate, diagnostic: DiagnosticDispatch?) {
        when (action) {
            is ConversationAction.Send -> sendDelegated(id, action.parts, action.answer, checkNotNull(diagnostic))
            is ConversationAction.Regenerate -> {
                turnCoordinator.regenerateAtMessage(id, action.messageId, action.expectedScope, diagnostic)
            }
            is ConversationAction.Continue -> turnCoordinator.continueFromBreakpoint(id, action.messageId, diagnostic)
            ConversationAction.ResumeQueue -> resumeInbox(id)
        }
    }

    // Serialize restore with the archive-only delete check, before any draft or task is discarded.
    private val archiveMutex = Mutex()

    override suspend fun perform(id: Uuid, action: ConversationAction) = perform(id, action, null)

    private suspend fun perform(id: Uuid, action: ConversationAction, diagnostic: DiagnosticDispatch?): ActionResult {
        val requestId = diagnostic?.send
        when (action) {
            is ConversationAction.Regenerate -> {
                if (!turnCoordinator.regenerateAtMessage(id, action.messageId, action.expectedScope, diagnostic)) {
                    throw ConversationRejected.Stale("Conversation is busy or changed before regenerate")
                }
            }
            is ConversationAction.Send -> {
                if (diagnostic != null) submit(id, action, diagnostic)
                else return sendPersonal(id, action)
            }
            is ConversationAction.EditQueued -> return changeQueue(id, action.itemId, action.parts, requestId)
            is ConversationAction.RemoveQueued -> return changeQueue(id, action.itemId, null, requestId)
            is ConversationAction.Immediate -> submit(id, action, diagnostic)
            ConversationAction.Stop -> stop(id, expected = null)
            is ConversationAction.Supplement -> {
                require(diagnostic == null && action.target.run.conversationId == id)
                checkNotNull(turnCoordinator.supplement(action)) {
                    "回答或补充已变化，未提交"
                }
            }
            is ConversationAction.Edit -> editMessage(id, action, requestId)
            is ConversationAction.Delete -> withLoadedSession(id) { session ->
                if (!session.deleteMessage(action)) {
                    throw ConversationRejected.Stale("消息、补充或执行状态已变化，请重新确认删除")
                }
                dispatchInbox(id)
            }
            is ConversationAction.Select -> selectMessageNode(id, action.nodeId, action.index, action.version)
            is ConversationAction.Fork -> return ActionResult(
                fork = withLoadedSession(id, createIfMissing = false) { session ->
                    copies.copying {
                        val source = session.forkSource(action.messageId, action.expectedPrefix)
                        val settings = settingsStore.awaitLoaded()
                        conversationStore.insertFork(source) { titles, copyFile ->
                            source.fork(action.messageId, titles, settings.dataAccess(source), action.expectedPrefix, copyFile)
                                ?.bindConfig(settings) ?: throw ConversationRejected.Missing("Message not found")
                        }
                    }
                }.also { postTurnCoordinator.onConversationForked(it) },
            )
            is ConversationAction.SetTitle -> metadataController.updateTitle(id, action.title)
            is ConversationAction.SetArchived -> archiveMutex.withLock {
                conversationRepo.setArchived(id, action.archived)
            }
            ConversationAction.DeleteArchived -> archiveMutex.withLock {
                if (conversationRepo.isArchived(id)) deleteConversation(id)
            }
            is ConversationAction.SetPrompt -> metadataController.updateConversationSystemPrompt(id, action.text)
            is ConversationAction.SetSupplementalPrompt -> metadataController.updateSupplementalPrompt(id, action.text)
            is Choice -> metadataController.configure(id, action)
            ConversationAction.RetainDraft -> withLoadedSession(id, createIfMissing = false) { it.retainDraft() }
            ConversationAction.Options -> return withLoadedSession(id, createIfMissing = false) { session ->
                val chat = session.committed.value
                val execution = session.execution.value
                ActionResult(
                    options = requestFactory.options(settingsStore.settingsFlow.value.localOptions(chat), chat, session.canSwitchPreset),
                    execution = execution,
                )
            }
            is ConversationAction.PreviewPreset -> return withLoadedSession(id) { session ->
                synchronized(session) {
                    session.requireSwitchable()
                    ActionResult(preset = session.committed.value.preview(settingsStore.settingsFlow.value, action.id))
                }
            }
            is ConversationAction.ApplyPreset -> withLoadedSession(id) { session ->
                check(session.updateConfiguration(transform = { current ->
                    session.requireSwitchable()
                    action.preview.commit(settingsStore.settingsFlow.value, current).also { revokeCapabilities(id) }
                }, persist = conversationRepo::updateConversationConfig)) { "会话已变更" }
                session.retainDraft()
            }
            is ConversationAction.Context -> return ActionResult(
                context = withLoadedSession(id, createIfMissing = false) { session ->
                    contextController.manageContext(session, action.command)
                },
            )
            is ConversationAction.Agreement -> withLoadedSession(id) { contextController.editAgreement(it, action) }
            is ConversationAction.Policy -> withLoadedSession(id) { contextController.updateContextPolicy(it, action) }
            is ConversationAction.Revise -> withLoadedSession(id) {
                contextController.reviseCheckpoint(it, action.checkpoint, action.text, action.version)
            }
            is ConversationAction.PreviewMaintenance -> return withLoadedSession(id, createIfMissing = false) {
                ActionResult(maintenance = contextController.preview(it, action.options))
            }
            is ConversationAction.Maintain -> return withLoadedSession(id, createIfMissing = false) {
                ActionResult(maintenance = contextController.maintain(it, action, requestId))
            }
            is ConversationAction.Trim -> withLoadedSession(id) {
                contextController.trimHistory(it, action.keep, action.version, requestId)
            }
            is ConversationAction.Compress -> withLoadedSession(id) {
                contextController.compressConversation(it, action.instructions, action.keep, requestId, action.version, action.range)
            }
            is ConversationAction.CompactAttachments -> withLoadedSession(id) {
                contextController.trimHistory(it, action.keep, action.version, requestId, attachmentsOnly = true)
            }
            is ConversationAction.RestoreAttachment -> withLoadedSession(id) {
                contextController.restoreAttachment(it, action.messageId, action.index, action.version)
            }
            is ConversationAction.IgnoreSignatures -> setGoogleThoughtSignaturesIgnored(id, action.messageId, action.ignored)
            ConversationAction.DumpRequest -> error("dump_request requires dedicated cross-session approval")
        }
        return ActionResult()
    }

    override fun getInboxFlow(conversationId: Uuid): StateFlow<InboxState> =
        sessionManager.getInboxFlow(conversationId)

    private suspend fun changeQueue(id: Uuid, itemId: Uuid, parts: List<UIMessagePart>?, editor: String?): ActionResult {
        val session = checkNotNull(sessionManager.get(id))
        val inbox = session.inbox
        require(parts?.isEmptyInputMessage() != true)
        val held = synchronized(session) {
            val item = inbox.state.value.items.singleOrNull { it.id == itemId } ?: error("队列已改变")
            when {
                item is QueuedNotice -> { check(parts == null); inbox.remove(itemId); null }
                parts == null && editor == null -> checkNotNull(inbox.beginEdit(itemId))
                else -> (item as QueuedMessage).also { check(it.isEditing) }
            }
        }
        val receipt = if (held == null) QueueReceipt.TRANSIENT else {
            val changed = try {
                session.changeQueued(held, parts?.toList(), editor)
            } catch (e: Throwable) {
                if (parts == null || editor != null) inbox.finishEdit(itemId)
                throw e
            }
            if (parts == null) diagnostics.progress(held.debugRequestId, "withdrawn", DebugExecution.CANCELLED)
            cleanupQueuedAttachments(held)
            changed
        }
        dispatchInbox(id)
        return ActionResult(queue = receipt)
    }

    override fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage? =
        sessionManager.get(conversationId)?.let { synchronized(it) { it.inbox.beginEdit(messageId) } }

    override fun cancelQueueEdit(conversationId: Uuid, messageId: Uuid) {
        val session = sessionManager.get(conversationId) ?: return
        synchronized(session) { session.inbox.finishEdit(messageId) }
        dispatchInbox(conversationId)
    }

    private fun cleanupQueuedAttachments(previous: QueuedMessage) =
        conversationStore.cleanupUnreferencedAttachmentUrls(previous.parts.localFileUrls())

    override suspend fun releaseUploadedAttachmentUrl(url: String): Boolean =
        conversationStore.releaseUnreferencedAttachmentUrl(url)

    private fun resumeInbox(conversationId: Uuid) {
        sessionManager.get(conversationId)?.inbox?.resume()
        dispatchInbox(conversationId)
    }

    private suspend fun sendPersonal(id: Uuid, action: ConversationAction.Send): ActionResult {
        // Sample before waiting for initialization, the writer or any earlier approval.
        val submittedGrant = collaboration.directorGrant(id)
        require(!action.parts.isEmptyInputMessage())
        val input = QueuedInput(Uuid.random(), action.parts.toList(), action.answer, action.searchOnly)
        return sessionManager.withSession(id) { session ->
            val receipt = session.enqueuePersonal(input, submittedGrant = submittedGrant) {
                initializeSession(session, newConversationAssistantId = action.assistantId, projectId = action.projectId)
            }
            dispatchInbox(id)
            ActionResult(queue = receipt)
        }
    }

    private fun sendDelegated(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        answer: Boolean = true,
        diagnostic: DiagnosticDispatch,
    ) {
        if (content.isEmptyInputMessage()) return
        val session = sessionManager.getOrCreate(conversationId)
        synchronized(session) {
            if (session.inbox.state.value.messages.isEmpty()) session.inbox.resume()
            session.inbox.enqueue(content, answer, diagnostic = diagnostic)
            diagnostics.progress(diagnostic.send, "queued")
            dispatchInbox(conversationId)
        }
    }

    override fun enqueueVoiceMessage(conversationId: Uuid, text: String): Deferred<String?> {
        val submittedGrant = collaboration.directorGrant(conversationId)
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
            session.inbox.enqueue(listOf(UIMessagePart.Text(text)), reply = reply, submittedGrant = submittedGrant)
            dispatchInbox(conversationId)
        }
        return reply
    }

    override fun postNotice(conversationId: Uuid, key: String, notice: UIMessagePart.Notice) {
        sessionManager.getOrCreate(conversationId).inbox.post(key, notice)
        dispatchInbox(conversationId)
    }

    /** 会话空闲时从收件箱开始下一轮：先发用户输入，只剩通知时单独开一轮 */
    private fun dispatchInbox(conversationId: Uuid): Job? {
        val session = sessionManager.get(conversationId) ?: return null
        synchronized(session) {
            if (!session.canStartNextTurn || session.submittingMessage != null) return null
            return when (val next = session.inbox.takeNext() ?: return collaboration.dispatch(session)) {
                is InboxTurn.Message -> {
                    session.submittingMessage = next.message
                    turnCoordinator.sendQueuedMessage(session, next.message)
                }

                InboxTurn.Notices -> turnCoordinator.sendQueuedNotices(session)
            }
        }
    }

    override fun handleDebugSendCardShown(observerId: Uuid, toolCallId: String) =
        crossSessionCoordinator.handleCardShown(observerId, toolCallId)

    override fun handleDebugSendApproval(observerId: Uuid, decision: DebugCardDecision) =
        crossSessionCoordinator.handleApproval(observerId, decision)

    override fun observeAcpPermission(id: Uuid) = sessionManager.getOrCreate(id).acpPermission

    override fun selectAcpPermission(id: Uuid, request: AcpPermission, option: AcpPermission.Option) =
        sessionManager.get(id)?.selectPermission(request, option) == true

    override suspend fun stopPermission(id: Uuid, request: AcpPermission) {
        val session = sessionManager.get(id) ?: return
        session.stopPermission(request).forEach { it.join() }
    }

    /** Only the local Android UI arms or disarms this backend. Never modify assistant defaults. */
    override suspend fun configureAcp(id: Uuid, enable: Boolean, expectedWorkspace: Uuid?) {
        withLoadedSession(id) { session ->
            val settings = settingsStore.awaitLoaded()
            val source = session.committed.value.bindConfig(settings)
            if (enable) workspaceRepository.acpTarget(source)
            session.update { latest ->
                if (enable) session.requireSwitchable()
                val base = latest.bindConfig(settings)
                val config = checkNotNull(base.config)
                check(!enable || (config.workspaceId == expectedWorkspace && !base.workspaceHostAccess &&
                    base.workspaceCwd == source.workspaceCwd)) { "工作区已变更，请重新选择" }
                revokeCapabilities(id)
                base.copy(config = config.copy(acp = if (enable) AcpConfig() else null))
            }
            session.retainDraft()
            session.flush()
        }
    }

    override fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String,
        answer: String?,
    ) = turnCoordinator.handleToolApproval(conversationId, toolCallId, approved, reason, answer)

    override suspend fun generateTitle(conversationId: Uuid, force: Boolean) =
        postTurnCoordinator.generateTitle(conversationId, force)

    private fun revokeCapabilities(id: Uuid, capability: Revocation = Revocation.WORKSPACE) {
        when (capability) {
            Revocation.WORKSPACE -> {
                backgroundShellManager.detachConversation(id, appScope)
                shellApprovalStore?.clearConversation(id.toString())
                collaboration.forget(id)
                crossSessionCoordinator.revokeConversation(id)
            }
            Revocation.SHELL -> {
                backgroundShellManager.detachConversation(id, appScope)
                shellApprovalStore?.clearConversation(id.toString())
            }
            Revocation.DIAGNOSTICS -> diagnostics.revokeObserver(id)
        }
    }

    override suspend fun updateWorkspaceCwd(conversationId: Uuid, workspaceCwd: String?) =
        metadataController.updateWorkspaceCwd(conversationId, workspaceCwd)

    override suspend fun toggleConversationPinned(conversationId: Uuid) =
        metadataController.toggleConversationPinned(conversationId)

    override suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) =
        metadataController.moveConversationToFolder(conversationId, folderId)

    override fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean =
        metadataController.hasGeneratingConversationInFolder(folderId)

    override suspend fun deleteFolder(folderId: Uuid) =
        metadataController.deleteFolder(folderId)

    override suspend fun deleteConversation(conversationId: Uuid) {
        collaboration.forget(conversationId)
        crossSessionCoordinator.revokeConversation(conversationId)
        // Pin the registered instance across cancellation/join, SQL and owner revocation. An
        // idle timer may already have passed its first check; it rechecks the ref before removal.
        val session = sessionManager.acquire(conversationId)
        try {
            val replacement = settingsStore.awaitLoaded().newConversation(conversationId, null, null)
            session.inbox.pause()
            withContext(NonCancellable) {
                var uploads = emptySet<String>()
                session.replace(replacement, existsInDatabase = false) { previous ->
                    uploads = conversationStore.deleteRecord(conversationId, previous, session.liveAttachmentUrls())
                }
                // [FORK-MERGE-POLICY: DRAFTS & HOST-SHELL] Revoke the draft owner only after SQL
                // succeeds. A failed deletion leaves its original input and attachments available.
                val discarded = chatDraftManager.discard(DraftKey.Conversation(conversationId))
                conversationStore.cleanupUnreferencedAttachmentUrls(discarded - uploads)
                diagnostics.contextJournal.clear(conversationId)
                shellApprovalStore?.clearConversation(conversationId.toString())
                appScope.launch { backgroundShellManager.killConversation(conversationId) }
                runCatching { conversationStore.afterDeletion(conversationId, uploads) }
            }
        } finally {
            session.release()
            if (session.deleted) sessionManager.removeIfIdle(session)
        }
    }

    override fun translateMessage(conversationId: Uuid, message: UIMessage, targetLanguage: Locale) {
        postTurnCoordinator.translateMessage(conversationId, message, targetLanguage)
    }

    override suspend fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        mutate(conversationId) { it.withTranslation(messageId, null) }
    }

    private suspend fun setGoogleThoughtSignaturesIgnored(
        conversationId: Uuid,
        messageId: Uuid,
        ignored: Boolean,
    ) {
        withLoadedSession(conversationId) { session ->
            session.update { latest ->
                check(!session.isGenerating) {
                    context.getString(R.string.chat_message_signature_blocked_generating)
                }
                latest.withGoogleThoughtSignaturesIgnored(messageId, ignored)
            }
            session.flush()
        }
    }

    private suspend fun editMessage(conversationId: Uuid, edit: ConversationAction.Edit, requestId: String?) {
        if (edit.parts.isEmptyInputMessage()) return
        mutate(conversationId) { conversation ->
            if (conversation.getMessageNodeByMessageId(edit.messageId)?.candidates != null &&
                (edit.version == null || ContextHistory(conversation).statusFor(edit.messageId)?.version != edit.version)) {
                throw ConversationRejected.Invalid("Branch changed during edit")
            }
            if (edit.expected != null && conversation.getMessageNodeByMessageId(edit.messageId)?.currentMessage != edit.expected) {
                throw ConversationRejected.Invalid("Message changed during edit")
            }
            try {
                conversation.editMessage(edit.messageId, edit.parts, requestId)
            } catch (e: ToolPartEditException) {
                throw ConversationRejected.Invalid(checkNotNull(e.message))
            }
        }
    }

    private suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int,
        version: String?,
    ) {
        mutate(conversationId) { conversation ->
            val targetNode = conversation.messageNodes.firstOrNull { it.id == nodeId }
                ?: throw ConversationRejected.Missing("Message node not found")
            if (targetNode.candidates != null && ContextHistory(conversation).statusFor(targetNode.selectedId)?.version != version) {
                throw ConversationRejected.Invalid("Branch changed during selection")
            }
            if (selectIndex !in targetNode.messages.indices) {
                throw ConversationRejected.Invalid("Invalid selectIndex")
            }
            if (targetNode.selectIndex == selectIndex) return@mutate conversation
            conversation.selectBranch(nodeId, selectIndex)
        }
    }

    override suspend fun toggleNodeFavorite(conversationId: Uuid, nodeId: Uuid) =
        nodeFavorites.toggle(conversationId, nodeId)

    override suspend fun stopExecution(conversationId: Uuid, executionId: Uuid) = stop(conversationId, executionId)

    private suspend fun stop(id: Uuid, expected: Uuid?): Boolean {
        val session = sessionManager.get(id) ?: return false
        val jobs = session.stop(expected)
        if (jobs.isEmpty() && expected == null) refreshDiagnostics(session)
        jobs.forEach { it.join() }
        return jobs.isNotEmpty()
    }
}
