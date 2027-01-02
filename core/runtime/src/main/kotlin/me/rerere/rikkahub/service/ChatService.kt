package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.fork
import kotlinx.coroutines.NonCancellable
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.LocalOptions
import me.rerere.rikkahub.data.ai.localProblem
import me.rerere.rikkahub.data.model.AcpConfig
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.service.acp.AcpPermission
import me.rerere.rikkahub.service.acp.AcpTurnHost
import java.util.Locale
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.model.newConversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
import me.rerere.rikkahub.data.ai.subagent.SourceSelection
import me.rerere.rikkahub.data.ai.subagent.SourceLine
import me.rerere.rikkahub.data.ai.subagent.subagentTask
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.data.model.ToolPartEditException
import me.rerere.rikkahub.data.model.editMessage
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.data.model.withGoogleThoughtSignaturesIgnored
import me.rerere.rikkahub.data.model.withTranslation

class ChatService(
    private val appScope: kotlinx.coroutines.CoroutineScope,
    private val host: GenerationHost,
    private val catalog: CatalogSource,
    private val requestFactory: ChatRequestFactory,
    private val diagnostics: ChatDiagnostics,
    private val environment: SessionEnvironment,
) : ChatControls {
    private val conversationStore = environment.openRecords(::liveAttachmentUrls, ::liveArchiveState)

    private fun liveAttachmentUrls() = sessionManager.snapshot().flatMapTo(LinkedHashSet()) { it.liveAttachmentUrls() }

    private fun liveArchiveState(id: Uuid, flushing: Uuid?): LiveArchiveState {
        val session = sessionManager.get(id)
        return LiveArchiveState(id != flushing && session?.isGenerating == true,
            session?.committed?.value?.toolArchiveIds().orEmpty())
    }

    suspend fun reconcilePendingReferenceCleanups() = conversationStore.reconcilePendingReferenceCleanups()

    private val sessionManager: ConversationSessionManager = ConversationSessionManager(
        scope = appScope,
        store = conversationStore,
        configuration = ConversationConfigurationSource {
            val snapshot = catalog.loaded()
            return@ConversationConfigurationSource { it.bindConfig(snapshot) }
        },
        createInitialConversation = { id ->
            Conversation.ofId(id, assistantId = catalog.current.defaultPreset)
        },
        onGenerationFinished = ::onSessionGenerationFinished,
        onSessionRemoved = { id -> postTurnCoordinator.onSessionRemoved(id) },
        onHistoryChange = { before, after -> work.historyChanged(before, after) },
    )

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
        sessions = sessionManager,
        initialize = ::ensureInitialized,
        host = environment.postTurn { err, convId, title, solution -> addError(err, convId, title, solution) },
    )

    private fun historyReader(id: Uuid, messages: () -> List<UIMessage>) =
        ConversationHistoryReader(environment.archives, id, messages)

    private val contextController = ConversationContextController(
        reader = ::historyReader,
        host = host,
        catalog = catalog,
        requestFactory = requestFactory,
        diagnostics = diagnostics,
        launchCompressingJob = { id, block ->
            launchGenerationJob(conversationId = id, activity = SessionActivity.Compressing, block = block)
        },
        onRefreshDiagnostics = ::refreshDiagnostics,
        onCompressionError = { id, error ->
            addError(error, id, title = host.text(ChatText.CompressConversation))
        },
    )

    private val metadataController = ConversationMetadataController(
        catalog = catalog,
        conversationStore = conversationStore,
        deleteFolderRow = environment::deleteFolder,
        requestHost = environment::requestHost,
        revoke = ::revokeCapabilities,
        sessionManager = sessionManager,
        withLoadedSession = { id, createIfMissing, block ->
            withLoadedSession(id, createIfMissing = createIfMissing, block = block)
        },
    )

    // The local confirmation port is deliberately absent from ConversationFacade.
    override val collaboration: CollaborationControls get() = work
    private val work = SessionCollaboration(
        sessions = sessionManager,
        loadExisting = { initializeSession(it, createIfMissing = false) },
        resources = { catalog.current.localResources(it) },
        workspace = { chat ->
            val options = requestFactory.options(catalog.current.localOptions(chat), chat, false)
            val key = options.environment.workspaceKey?.takeIf { options.environment.workspaceReady }
            if (key == null) null else environment.collaborationWorkspace(options.selected.workspaceId.toString())
                ?.takeIf { it.key == key }
        },
        launchJob = { id, block -> launchGenerationJob(id, block = block) },
        runReceived = { session, committed, pendingStart ->
            try {
                turnCoordinator.runTurn(session, firstSend = committed.config?.pendingFirstSend == true,
                    confirmed = committed, pendingStart = pendingStart)
                _generationDoneFlow.emit(session.id)
            } catch (error: Exception) {
                turnCoordinator.reportFailure(session, error, ChatText.Generation)
            }
        },
    )

    private val turnCoordinator: ConversationTurnCoordinator = ConversationTurnCoordinator(
        host = host,
        catalog = catalog,
        requestFactory = requestFactory,
        sessionManager = sessionManager,
        conversationStore = conversationStore,
        turnEngine = TurnEngine(work::settled),
        collaboration = work,
        acp = AcpTurnHost { environment.acpTarget(it) },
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
        work.clear()
        sessionManager.cleanup()
    }

    init {
        environment.watchDrafts(::canAttachDraft, conversationStore::cleanupUnreferencedAttachmentUrls)
        appScope.launch(Dispatchers.IO) {
            try {
                environment.migrateLegacy { id, preset ->
                    sessionManager.withSession(id) { session ->
                        session.initialize(
                            create = {
                                // A deleted preset remains an unresolved reference. Never adopt the current one.
                                Conversation.ofId(id, preset).bindConfig(catalog.loaded())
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
                java.util.logging.Logger.getLogger("ChatDraft").log(java.util.logging.Level.WARNING, "Legacy draft not imported; original retained", e)
            }
        }
        appScope.launch {
            environment.notices.collect { event ->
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
            session.inbox.failReplyWaiters(host.text(ChatText.VoiceToolApproval))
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
        val session = sessionManager.get(conversationId) ?: return null
        return environment.preview(selection,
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
        )
    }

    override fun observeStream(conversationId: Uuid) =
        sessionManager.observeStream(conversationId, errors, catalog.changes, ::ensureInitialized)

    override suspend fun getConversation(conversationId: Uuid): Conversation? =
        sessionManager.readCommitted(conversationId) {
            // The recovery loader may write a repaired row. Only initialize() may do that.
            conversationStore.read(conversationId)?.bindConfig(catalog.loaded())
        }

    private val crossSessionCoordinator = CrossSessionCoordinator(
        scope = appScope,
        diagnostics = diagnostics,
        monotonicClock = environment::elapsedMillis,
        runtimeVersion = environment.runtimeVersion,
        host = object : CrossSessionHost {
            override val resourceChanges = catalog.changes
            override val requestMeter get() = requestFactory.requestMeter
            override fun resources(chat: Conversation) = catalog.current.localResources(chat)
            override fun picker(chat: Conversation) = catalog.current.localOptions(chat)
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
                historyReader(conversationId, messages)

            override suspend fun writeWorkspaceDebugFile(
                workspaceId: String,
                fileName: String,
                content: String,
            ): String? = environment.writeDebug(workspaceId, ".debug/$fileName", content)

            override fun launchObserverJob(observerId: Uuid, block: suspend () -> Unit): Job =
                launchGenerationJob(observerId, block = block)

            override suspend fun continueObserverTurn(session: ConversationSession, claim: ReplyClaim) {
                turnCoordinator.runTurn(session, claim = claim)
            }

            override suspend fun emitObserverTurnDone(observerId: Uuid) {
                _generationDoneFlow.emit(observerId)
            }

            override suspend fun reportObserverApprovalFailure(session: ConversationSession, error: Exception) {
                turnCoordinator.reportFailure(session, error, ChatText.ToolApproval)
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

    override fun collaborationDirectory() = conversationStore.observeDirectory()

    override suspend fun assignmentReceipts(calls: Set<Uuid>) = conversationStore.assignmentReceipts(calls)

    override suspend fun reportReceipts(orders: Set<InputOrigin.Assignment>) = conversationStore.reportReceipts(orders)

    override suspend fun collaborationPeer(id: Uuid, candidate: Uuid?): CollaborationPeer? {
        val chat = getConversation(id) ?: return null
        return CollaborationPeer(id, candidate?.let { chat.getMessageNodeByMessageId(it)?.id })
    }

    override suspend fun diagnosticCandidates(observer: Uuid) = conversationStore.diagnosticCandidates(observer)

    override suspend fun authorizeDiagnostics(observerId: Uuid, targetId: Uuid): String? =
        crossSessionCoordinator.authorizeDiagnostics(observerId, targetId)

    suspend fun readDebug(observer: Uuid, args: JsonObject): String =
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
            session.committed.value.historyEstimate(catalog.loaded(), requestFactory.requestMeter)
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
        return sessionManager.generationJob(conversationId, keepAliveInBackground, activity, host, block)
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
                val folder = projectId?.takeIf { conversationStore.folderExists(it) }
                val draft = catalog.loaded().newConversation(conversationId, newConversationAssistantId, folder)
                if (newConversationAssistantId == draft.assistantId &&
                    catalog.current.assistantId != draft.assistantId
                ) {
                    catalog.selectAssistant(draft.assistantId)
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
                    environment.copying {
                        val source = session.forkSource(action.messageId, action.expectedPrefix)
                        val settings = catalog.loaded()
                        conversationStore.insertFork(source) { titles, copyFile ->
                            source.fork(action.messageId, titles, settings.dataAccess(source), action.expectedPrefix, copyFile)
                                ?.bindConfig(settings) ?: throw ConversationRejected.Missing("Message not found")
                        }
                    }
                }.also { postTurnCoordinator.onConversationForked(it) },
            )
            is ConversationAction.SetTitle -> metadataController.updateTitle(id, action.title)
            is ConversationAction.SetArchived -> archiveMutex.withLock {
                conversationStore.setArchived(id, action.archived)
            }
            ConversationAction.DeleteArchived -> archiveMutex.withLock {
                if (conversationStore.isArchived(id)) deleteConversation(id)
            }
            is ConversationAction.SetPrompt -> metadataController.updateConversationSystemPrompt(id, action.text)
            is ConversationAction.SetSupplementalPrompt -> metadataController.updateSupplementalPrompt(id, action.text)
            is Choice -> metadataController.configure(id, action)
            ConversationAction.RetainDraft -> withLoadedSession(id, createIfMissing = false) { it.retainDraft() }
            ConversationAction.Options -> return withLoadedSession(id, createIfMissing = false) { session ->
                val chat = session.committed.value
                val execution = session.execution.value
                ActionResult(
                    options = requestFactory.options(catalog.current.localOptions(chat), chat, session.canSwitchPreset),
                    execution = execution,
                )
            }
            is ConversationAction.PreviewPreset -> return withLoadedSession(id) { session ->
                synchronized(session) {
                    session.requireSwitchable()
                    ActionResult(preset = session.committed.value.preview(catalog.current, action.id))
                }
            }
            is ConversationAction.ApplyPreset -> withLoadedSession(id) { session ->
                check(session.updateConfiguration(transform = { current ->
                    session.requireSwitchable()
                    action.preview.commit(catalog.current, current).also { revokeCapabilities(id) }
                }, persist = conversationStore::saveConfiguration)) { "会话已变更" }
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
        val submittedGrant = work.directorGrant(id)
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
        val submittedGrant = work.directorGrant(conversationId)
        val session = sessionManager.getOrCreate(conversationId)
        val reply = CompletableDeferred<String?>()
        synchronized(session) {
            check(text.isNotBlank()) { host.text(ChatText.VoiceEmpty) }
            check(!session.inbox.state.value.paused || session.inbox.state.value.messages.isEmpty()) {
                host.text(ChatText.VoiceResumeQueue)
            }
            check(!session.committed.value.isAwaitingToolApproval) {
                host.text(ChatText.VoiceToolsBeforeResume)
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
        return session.startInbox(
            message = { turnCoordinator.sendQueuedMessage(session, it) },
            notices = { turnCoordinator.sendQueuedNotices(session) },
        ) ?: work.dispatch(session)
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
            val settings = catalog.loaded()
            val source = session.committed.value.bindConfig(settings)
            if (enable) environment.acpTarget(source)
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
                environment.detachShell(id)
                environment.clearApprovals(id)
                work.forget(id)
                crossSessionCoordinator.revokeConversation(id)
            }
            Revocation.SHELL -> {
                environment.detachShell(id)
                environment.clearApprovals(id)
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
        work.forget(conversationId)
        crossSessionCoordinator.revokeConversation(conversationId)
        // Pin the registered instance across cancellation/join, SQL and owner revocation. An
        // idle timer may already have passed its first check; it rechecks the ref before removal.
        val session = sessionManager.acquire(conversationId)
        try {
            val replacement = catalog.loaded().newConversation(conversationId, null, null)
            session.inbox.pause()
            withContext(NonCancellable) {
                var uploads = emptySet<String>()
                session.replace(replacement, existsInDatabase = false) { previous ->
                    uploads = conversationStore.deleteRecord(conversationId, previous, session.liveAttachmentUrls())
                }
                // [FORK-MERGE-POLICY: DRAFTS & HOST-SHELL] Revoke the draft owner only after SQL
                // succeeds. A failed deletion leaves its original input and attachments available.
                val discarded = environment.discardDraft(conversationId)
                conversationStore.cleanupUnreferencedAttachmentUrls(discarded - uploads)
                diagnostics.contextJournal.clear(conversationId)
                environment.clearApprovals(conversationId)
                appScope.launch { environment.killShell(conversationId) }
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
                    host.text(ChatText.ChatMessageSignatureBlockedGenerating)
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

    val favoriteChanges = FavoriteChanges(sessionManager)

    override suspend fun toggleNodeFavorite(conversationId: Uuid, nodeId: Uuid) {
        favoriteChanges.changeFavorite(conversationId, nodeId) { it?.let { target -> environment.toggleFavorite(target) } }
    }

    override suspend fun stopExecution(conversationId: Uuid, executionId: Uuid) = stop(conversationId, executionId)

    private suspend fun stop(id: Uuid, expected: Uuid?): Boolean {
        val session = sessionManager.get(id) ?: return false
        val jobs = session.stop(expected)
        if (jobs.isEmpty() && expected == null) refreshDiagnostics(session)
        jobs.forEach { it.join() }
        return jobs.isNotEmpty()
    }
}
