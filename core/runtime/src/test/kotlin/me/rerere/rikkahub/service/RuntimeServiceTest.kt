package me.rerere.rikkahub.service

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.util.ReplayTarget
import me.rerere.ai.util.RequestFiles
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.RetryAttempt
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.rikkahub.data.ai.*
import me.rerere.rikkahub.data.ai.context.ContextAction
import me.rerere.rikkahub.data.ai.context.ContextCommand
import me.rerere.rikkahub.data.ai.context.ContextResponse
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.history.HistoryText
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.context.RequestMeter
import me.rerere.rikkahub.data.ai.history.ArchiveReader
import me.rerere.rikkahub.data.ai.subagent.SourceSelection
import me.rerere.rikkahub.data.ai.subagent.SubagentTask
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.service.acp.AcpTarget
import me.rerere.search.SearchCommonOptions
import org.junit.Assert.*
import org.junit.Test

/** Only row IO, the model wire and host effects are simulated. Never calls a turn, a scheduler or a session. */
class RuntimeServiceTest : CatalogSource, ConversationCatalog, SessionEnvironment, GenerationHost, PostTurnHost,
    ConversationRecords, Provider<ProviderSetting>, ChatRequestHost {
    private val a = Uuid.random()
    private val b = Uuid.random()
    private val workspaceId = Uuid.random()
    private val models = listOf("alpha", "beta").map { Model(it, abilities = listOf(ModelAbility.TOOL)) }
    private val provider = ProviderSetting.OpenAI(apiKey = "offline", baseUrl = "https://offline.invalid/v1", models = models)
    override val changes = flowOf(Unit)
    override val current get() = this
    override suspend fun loaded() = this
    override val assistantId = Uuid.random()
    override val defaultPreset = assistantId
    override val defaultSearch = null
    override val searchIds = emptySet<Uuid>()
    override val serverIds = emptySet<Uuid>()
    override val quickIds = emptySet<Uuid>()
    override fun preset(id: Uuid) = null
    override fun legacyPreset(id: Uuid) = null
    override val providers get() = listOf(provider)
    override val mcpServers = emptyList<me.rerere.rikkahub.data.ai.mcp.McpServerConfig>()
    override val searchServices = emptyList<me.rerere.search.SearchServiceOptions>()
    override val searchCommonOptions = SearchCommonOptions()
    override val ocrModelId = Uuid.random()
    override var retry = RetryPolicy.NONE
    override val nickname = "test"
    override val ocrPrompt = ""
    override val reasoning = { _: LocalExecutionTarget, _: TextGenerationParams -> null }
    override fun remembered(preset: Uuid) = ModelChoice(models.first().id)
    override fun grant(id: Uuid) = null
    override suspend fun selectAssistant(id: Uuid) = Unit
    override suspend fun rememberFirstSend(preset: Uuid, target: LocalExecutionTarget) = Unit

    private fun seed(id: Uuid, index: Int, limit: Int?) = Conversation.ofId(id, assistantId).copy(
        title = models[index].modelId,
        config = ConversationConfig(chatModelId = models[index].id, defaults = PresetDefaults(emptyList()),
            role = ConversationRole("saved", "remember-me", null, null, null, false, false, 0)),
        contextState = ConversationContext(policy = ConversationContextPolicy(triggerTokens = 1000,
            keepRecentAgentSteps = 1, allowHandoff = false, strictInputTokens = limit)),
    )
    private val rows = ConcurrentHashMap<Uuid, Conversation>()
    private val queue = ConcurrentHashMap<Uuid, List<QueuedInput>>()
    private val commits = CopyOnWriteArrayList<ConversationWrite>()
    private var failHandoff = false
    override suspend fun read(id: Uuid) = rows[id]
    override suspend fun readQueue(id: Uuid) = queue[id].orEmpty()
    override suspend fun changeQueue(id: Uuid, previous: QueuedInput?, next: QueuedInput?) {
        val prior = readQueue(id)
        check(previous == null || previous in prior)
        queue[id] = if (previous == null) prior + checkNotNull(next) else prior.mapNotNull { if (it == previous) next else it }
    }
    override suspend fun updateConversationConfig(conversation: Conversation) = saveConfiguration(conversation)
    override suspend fun saveConfiguration(current: Conversation) { rows[current.id] = current }
    override suspend fun write(request: ConversationWrite): Conversation {
        request.beforeCommit?.invoke()
        val id = request.current.id
        request.handoff?.let {
            check(!failHandoff) { "failed atomic write" }
            check(readQueue(id).first() == it)
            changeQueue(id, it, null)
        }
        rows[id] = request.current
        commits += request
        return request.current
    }
    override suspend fun afterWrite(current: Conversation, removed: RemovedConversationReferences) = true
    override fun observeDirectory() = flowOf(rows.values.map {
        ConversationSummary(it.id, it.assistantId, it.title, false, it.createAt, it.updateAt, null, "")
    })
    override suspend fun assignmentReceipts(calls: Set<Uuid>) = rows.values.flatMap { it.collaborationHistory().received }.filter { it.call in calls }
    override suspend fun reportReceipts(orders: Set<InputOrigin.Assignment>) = rows.values.flatMap { it.collaborationHistory().reports }.filter { it.assignment in orders }
    override suspend fun diagnosticCandidates(observer: Uuid) = emptyList<Conversation>()
    override suspend fun updateTitle(id: Uuid, title: String) = error("no rename")
    private val folder = Uuid.random()
    override suspend fun updatePinStatus(id: Uuid, pinned: Boolean) {
        rows[id] = rows.getValue(id).copy(isPinned = pinned)
    }
    override suspend fun folderExists(folder: Uuid) = folder == this.folder
    override suspend fun updateConversationFolderId(id: Uuid, folder: Uuid?): Boolean {
        rows[id] = rows.getValue(id).copy(folderId = folder)
        return true
    }
    override suspend fun setArchived(id: Uuid, archived: Boolean) = error("no archive")
    override suspend fun isArchived(id: Uuid) = false
    override suspend fun insertFork(source: Conversation, build: (Set<String>, (String) -> String) -> Conversation) =
        build(emptySet()) { it }.also { rows[it.id] = it }
    override suspend fun deleteRecord(conversationId: Uuid, previous: Conversation?, pendingUrls: Set<String>) = error("no deletion")
    override suspend fun afterDeletion(id: Uuid, candidates: Set<String>) = Unit
    override suspend fun reconcilePendingReferenceCleanups() = true
    override fun cleanupUnreferencedAttachmentUrls(candidates: Set<String>) = Unit
    override suspend fun releaseUnreferencedAttachmentUrl(url: String) = false

    override val runtimeVersion = "offline"
    override fun elapsedMillis() = System.nanoTime() / 1_000_000
    override val notices = emptyFlow<BackgroundShellNoticeEvent>()
    override val archives = object : ArchiveReader {
        override suspend fun <T> withArchive(
            conversationId: Uuid, archiveId: String, expectedBytes: Long?, prefix: String,
            block: suspend HistoryText.() -> T,
        ): T = error("inline evidence must not depend on files")
    }
    override fun openRecords(uploads: () -> Set<String>, archives: (Uuid, Uuid?) -> LiveArchiveState) = this
    override fun postTurn(error: (Throwable, Uuid?, String?, ChatErrorSolution?) -> Unit) = this
    override fun watchDrafts(owner: (Uuid) -> Boolean, orphaned: (Set<String>) -> Unit) = Unit
    override suspend fun migrateLegacy(retain: suspend (Uuid, Uuid) -> Boolean) = Unit
    override fun discardDraft(id: Uuid) = emptySet<String>()
    override suspend fun deleteFolder(id: Uuid) = error("no folder")
    override suspend fun toggleFavorite(target: NodeFavoriteTarget) = error("no favorite")
    override suspend fun copying(block: suspend () -> Conversation) = block()
    override suspend fun requestHost(workspace: Uuid) = error("device unavailable")
    override fun detachShell(id: Uuid) = Unit
    override fun clearApprovals(id: Uuid) = Unit
    override suspend fun killShell(id: Uuid) = Unit
    override suspend fun collaborationWorkspace(id: String) = null
    override suspend fun writeDebug(id: String, name: String, content: String) = null
    override suspend fun preview(selection: SourceSelection, current: () -> Pair<SubagentTask, Uuid>?) = null
    override fun acquire(conversationId: Uuid, executionId: Uuid, activity: SessionActivity) = null
    override fun preview(id: Uuid, message: UIMessage, sender: String) = Unit
    override suspend fun saved(id: Uuid, sender: String, preview: String) = Unit
    override fun aborted(id: Uuid, sender: String) = Unit
    override fun recordFailure(error: Throwable) { error.printStackTrace() }
    override fun text(key: ChatText) = key.name
    override fun retryStatus(attempt: RetryAttempt) = "retry"

    private var metadataEnabled = false
    private val titleWaiting = CompletableDeferred<Unit>()
    private val readyTitle = CompletableDeferred<Unit>()
    private val suggestionStarted = CompletableDeferred<Unit>()
    private val releaseSuggestion = CompletableDeferred<Unit>()
    private val submittedTitle = CopyOnWriteArrayList<String>()
    private val submittedSuggestion = CopyOnWriteArrayList<String>()
    private val savedTitle = CopyOnWriteArrayList<String>()
    private val savedSuggestion = CopyOnWriteArrayList<String>()

    private fun auxiliaryRequest(): AuxiliaryRequest {
        val route = targetFor(models.first())
        return AuxiliaryRequest(route, "", me.rerere.ai.core.ReasoningLevel.AUTO) { route }
    }
    override suspend fun titleRequest(force: Boolean): AuxiliaryRequest? {
        if (!metadataEnabled) return null
        titleWaiting.complete(Unit)
        readyTitle.await()
        return auxiliaryRequest()
    }
    override suspend fun suggestionRequest() = if (metadataEnabled) auxiliaryRequest() else null
    override suspend fun translationRequest() = error("no translation")

    private fun branch(chat: Conversation) = ContextHistory(chat).modelBranch.joinToString { it.toText() }
    override suspend fun requestTitle(request: AuxiliaryRequest, conversation: Conversation): String {
        request.requireCurrent()
        submittedTitle += branch(conversation)
        return "title"
    }
    override suspend fun persistTitle(conversationId: Uuid, title: String) { savedTitle += title }
    override fun onTitleError(conversationId: Uuid, error: Throwable) = throw error
    override suspend fun requestSuggestions(request: AuxiliaryRequest, conversation: Conversation): List<String> {
        request.requireCurrent()
        submittedSuggestion += branch(conversation)
        suggestionStarted.complete(Unit)
        releaseSuggestion.await()
        return listOf("suggestion-from-private-marker")
    }
    override suspend fun persistSuggestions(conversationId: Uuid, suggestions: List<String>) { savedSuggestion.addAll(suggestions) }
    override fun translatingPlaceholder() = ""
    override fun streamTranslation(request: AuxiliaryRequest, sourceText: String, targetLanguage: Locale, onPartial: (String) -> Unit) = emptyFlow<String>()
    override fun onTranslationError(conversationId: Uuid, error: Throwable) = throw error
    override fun scheduleMemoryOnTurnFinished(conversation: Conversation) = Unit
    override fun notifyMemoryConversationLeft(conversationId: Uuid) = Unit
    override suspend fun notifyMemoryConversationForked(conversation: Conversation) = Unit

    private val native = mutableListOf<Pair<String?, String>>()
    override suspend fun acpTarget(chat: Conversation) = AcpTarget("offline") { prior, check, run ->
        check()
        run("remote", TurnBackend { messages, sink ->
            native += prior to messages.single().toText()
            sink.onEvent(TurnEvent.Finished(UIMessage.assistant("visible-native").copy(stopReason = AssistantStopReason.COMPLETED), AgentFinishReason.Completed))
        })
    }
    private fun text(value: String) = listOf(UIMessagePart.Text(value))
    private val writes = CopyOnWriteArrayList<Uuid>()
    private var evidence: (String) -> String = { "evidence-$it" }
    private var onRead: suspend () -> Unit = {}
    private val reads = CopyOnWriteArrayList<String>()
    override fun prompt(binding: LocalTurnBinding, nickname: String) = SystemPromptVariables(binding.role.name,
        binding.target.model.displayName, "today", "test", "UTC", "offline", "none", nickname)
    override fun invalidSummary() = "invalid summary"
    override fun render(document: UIMessagePart.Document, file: java.io.File,
        spec: me.rerere.rikkahub.data.ai.transformers.VisualBookSpec, progress: (String) -> Unit) = error("no book")
    override val media = GeneratedMediaSaver { error("no images") }
    override suspend fun memory(id: String) = error("no memory")
    override suspend fun options(inputs: LocalOptions, chat: Conversation, switchable: Boolean, executing: Boolean) =
        chat.options(inputs, switchable, if (chat.config?.workspaceId == workspaceId)
            ToolEnvironment(workspaceReady = true, localWorkspace = true) else ToolEnvironment())
    override suspend fun tools(resources: LocalResources, scope: LocalTurnScope, options: ConversationOptions,
        conversationId: Uuid, live: LiveTurn, currentHandoff: suspend () -> JsonObject,
        currentHistory: () -> Pair<ContextHistory, Uuid?>) = listOf(
        Tool("write", "change", needsApproval = { true }) { writes += conversationId; text("changed") },
        Tool("inspect", "read") { args -> reads += args.toString(); onRead(); text(evidence(args.toString())) },
    )
    private data class Request(val model: String, val messages: List<UIMessage>, val tools: List<String>)
    private val sent = CopyOnWriteArrayList<Request>()
    private var script: suspend (Request, Int) -> List<UIMessagePart> = { r, _ -> text("${r.model}-answer") }
    override suspend fun listModels(providerSetting: ProviderSetting) = models
    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("no stream")
    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
        val request = Request(params.model.modelId, messages, params.tools.map { it.name })
        sent += request
        val reply = script(request, sent.size)
        return TextGenerationResult("test", request.model, UIMessage.assistant("").copy(parts = reply),
            if (reply.any { it is UIMessagePart.Tool }) "tool_calls" else "stop")
    }

    private lateinit var service: ChatService
    private lateinit var parent: CompletableJob
    private lateinit var residents: Set<Job>
    private val meter = RequestMeter.create(
            resolveReplay = { provider, params ->
                ReplayTarget(
                    provider = provider,
                    params = params,
                    googleOrigin = { "google:${it.id}:test" },
                    generationOverrides = { JsonObject(emptyMap()) },
                    nativeServer = { _, _, _ -> false },
                    chatReasoningIndices = { emptySet() },
                    openRouterDetails = { false },
                )
            },
            files = RequestFiles.NONE,
        )

    private suspend fun open() {
        parent = SupervisorJob()
        val scope = CoroutineScope(parent + Dispatchers.Unconfined)
        val factory = ChatRequestFactory({ this }, UsageRecorder { _, _, _, _ -> }, meter, this)
        service = ChatService(scope, this, this, factory, ChatDiagnostics(scope) { error("no journal") }, this)
        residents = parent.children.toSet()
        listOf(a, b).forEach { service.addConversationReference(it); service.initialize(it) }
    }
    private suspend fun settle() {
        service.observeRunningIds().first { it.isEmpty() }
        while (true) {
            val pending = parent.children.filterNot { it in residents }.toList()
            if (pending.isEmpty()) break
            pending.joinAll()
        }
    }
    private suspend fun reopen() { parent.cancelAndJoin(); open() }
    private fun fixture(limit: Int? = null, metadata: Boolean = false, block: suspend () -> Unit) = runBlocking {
        metadataEnabled = metadata
        rows[a] = seed(a, 0, limit).let { if (metadata) it.copy(title = "") else it }
        rows[b] = seed(b, 1, limit)
        open()
        try { withTimeout(15000) { block() } } finally { parent.cancelAndJoin() }
    }
    private suspend fun send(value: String) = service.perform(a, ConversationAction.Send(text(value)))
    private fun call(name: String, args: String = "{}") = UIMessagePart.Tool(Uuid.random().toString(), name, args)
    private fun Request.body() = messages.joinToString { it.toText() }

    @Test fun `failure before input commit keeps exact row and reopen pauses until manual handoff`() = fixture {
        failHandoff = true
        send("once")
        settle()
        val row = readQueue(a).single()
        assertTrue(sent.isEmpty())
        assertTrue(rows.getValue(a).messageNodes.isEmpty())
        failHandoff = false
        reopen()
        assertTrue(service.getInboxFlow(a).value.paused)
        assertTrue(sent.isEmpty())
        service.perform(a, ConversationAction.Configure(modelId = models.last().id))
        service.historyEstimate(a)
        assertTrue(sent.isEmpty())
        service.perform(a, ConversationAction.ResumeQueue)
        settle()
        assertEquals(listOf("beta"), sent.map { it.model })
        assertEquals(1, commits.count { it.handoff == row })
        assertTrue(readQueue(a).isEmpty())
        reopen()
        assertEquals("beta-answer", rows.getValue(a).currentMessages.last().toText())
        assertEquals(1, sent.size)
    }

    @Test fun `client approval then native attach and load then client sees only remote evidence`() = fixture {
        script = { _, n -> if (n == 1) listOf(call("write")) else text("local") }
        send("first"); settle()
        assertTrue(writes.isEmpty())
        val card = rows.getValue(a).pendingToolCalls.single()
        assertTrue(service.handleToolApproval(a, card.approvalId, true).await()); settle()
        assertEquals(listOf(a), writes)
        service.perform(a, Choice.Workspace(workspaceId))
        service.configureAcp(a, true, workspaceId)
        send("native-1"); settle()
        send("native-2"); settle()
        assertEquals(listOf(null to "native-1", "remote" to "native-2"), native)
        assertFalse(service.handleToolApproval(a, card.approvalId, true).await())
        service.configureAcp(a, false, workspaceId)
        send("back"); settle()
        assertTrue(sent.last().body().contains("visible-native"))
        assertEquals(listOf(a), writes)
    }

    @Test fun `parallel results commit before local compilation soft preference does not trigger handoff`() = fixture {
        script = { _, n -> if (n == 1) listOf(call("inspect", """{"id":1}"""), call("inspect", """{"id":2}""")) else {
            assertEquals(2, rows.getValue(a).currentMessages.flatMap { it.getTools() }.count { it.output.isNotEmpty() })
            text("adopted")
        } }
        send("protected ".repeat(2500)); settle()
        assertEquals(2, reads.size)
        assertEquals(2, sent.size)
        assertTrue(sent.all { it.tools.isNotEmpty() })
        assertEquals(2, sent.last().messages.flatMap { it.getTools() }.count { it.output.isNotEmpty() })
        assertEquals("adopted", rows.getValue(a).currentMessages.last().toText().takeLast(7))
    }

    @Test fun `protected input over hard ceiling dispatches neither main nor summary`() = fixture(1000) {
        send("protected ".repeat(3000)); settle()
        assertTrue(sent.isEmpty())
        assertTrue(service.errors.value.isNotEmpty())
        assertEquals(1, commits.count { it.handoff != null })
    }

    @Test fun `saved choices without template bind parallel results and exactly one supplement across retry restart and explicit handover`() = fixture {
        retry = RetryPolicy(1, kotlin.time.Duration.ZERO)
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<Unit>()
        onRead = { reading.complete(Unit); release.await() }
        script = { _, n -> when (n) {
            1 -> listOf(call("inspect", """{"row":1}"""), call("inspect", """{"row":2}"""))
            2 -> throw java.io.IOException("retry without adopting a second copy")
            3 -> listOf(call("inspect", """{"row":3}"""))
            4 -> { pending.complete(Unit); awaitCancellation() }
            5 -> listOf(call("write"))
            6 -> text("handed over")
            7 -> text("queued once")
            else -> error("unexpected dispatch $n")
        } }
        assertNull(preset(assistantId))
        send("investigate")
        reading.await()
        val target = checkNotNull(rows.getValue(a).supplementTarget())
        service.perform(a, ConversationAction.Supplement(target, text("limit to local")))
        send("later")
        assertEquals(text("later"), readQueue(a).single().parts)
        service.perform(a, ConversationAction.Configure(modelId = models.last().id))
        release.complete(Unit)
        pending.await()
        assertEquals(List(4) { "alpha" }, sent.map { it.model })
        for (request in sent.slice(1..2)) {
            assertTrue(request.body().contains("limit to local"))
            assertEquals(2, request.messages.flatMap { it.getTools() }.count { it.output.isNotEmpty() })
        }
        val old = service.observeExecution(a).filterNotNull().first().id
        assertTrue(service.stopExecution(a, old)); settle(); reopen()
        assertTrue(service.getInboxFlow(a).value.paused)
        assertEquals(4, sent.size)
        val answer = rows.getValue(a).messageNodes.last().currentMessage.id
        service.perform(a, ConversationAction.Continue(answer)); settle()
        assertEquals("beta", sent.last().model)
        assertTrue(sent.last().body().contains("limit to local"))
        assertFalse(sent.last().body().contains("later"))
        assertTrue(writes.isEmpty())
        val approval = rows.getValue(a).pendingToolCalls.single()
        assertTrue(service.handleToolApproval(a, approval.approvalId, true).await()); settle()
        val candidate = rows.getValue(a).messageNodes.single { it.selectedId == answer }.selectedCandidate!!
        val steps = candidate.originals.filterIsInstance<ModelStep>()
        val accepted = candidate.originals.filterIsInstance<ModelResponse>()
        val attempts = candidate.originals.filterIsInstance<ModelAttempt>()
        assertEquals(1, steps.flatMap { it.supplements }.size)
        assertEquals(2, attempts.count { it.stepId == steps[1].id })
        assertEquals(attempts[2].id, accepted[1].attemptId)
        assertEquals(listOf(models[0].id, models[0].id, models[1].id, models[1].id), accepted.map { response ->
            steps.single { it.id == response.stepId }.source.modelId
        })
        assertEquals(4, candidate.calls.size)
        assertTrue(service.getInboxFlow(a).value.paused)
        service.perform(a, ConversationAction.ResumeQueue); settle()
        assertEquals(List(4) { "alpha" } + List(3) { "beta" }, sent.map { it.model })
        assertTrue(sent.last().body().contains("later"))
        assertEquals(3, reads.size)
        assertEquals(listOf(a), writes)
        assertTrue(readQueue(a).isEmpty())
        reopen()
        assertEquals(7, sent.size)
    }

    @Test fun `two older batches can shrink without changing a pin the new pair or the archived sources`() = fixture {
        evidence = { id -> "page-$id:" + if ("old" in id) "bulk-$id".repeat(900) else "fresh" }
        script = { _, n -> when (n) {
            1 -> listOf(call("inspect", """{"old":1}"""))
            2 -> listOf(call("inspect", """{"old":2}"""))
            3 -> listOf(call("inspect", """{"old":3}"""))
            4 -> text("collected")
            5 -> listOf(call("inspect", """{"new":1}"""), call("inspect", """{"new":2}"""))
            6 -> text("compared")
            else -> error("unexpected request $n")
        } }
        send("collect three pages"); settle()
        val original = rows.getValue(a).messageNodes.last().selectedCandidate!!
        assertEquals(3, original.calls.size)
        suspend fun act(action: ContextAction, part: Int): ContextResponse {
            val status = checkNotNull(ContextHistory(rows.getValue(a)).statusFor(original.id))
            val request = ContextCommand(original.id, status.version, action, part)
            return checkNotNull(service.perform(a, ConversationAction.Context(request)).context)
        }
        act(ContextAction.PIN_TOOL, 2)
        val pins = rows.getValue(a).contextState.pins
        assertEquals(1, pins.size)
        service.perform(a, ConversationAction.Configure(modelId = models.last().id))
        reopen()
        send("compare the third with two fresh pages"); settle()
        assertEquals(listOf("alpha", "alpha", "alpha", "alpha", "beta", "beta"), sent.map { it.model })
        val saved = rows.getValue(a)
        val refs = saved.contextState.trimmed.filterNot { it.manual }
        assertEquals(2, refs.map { it.messageId }.distinct().size)
        assertEquals(pins, saved.contextState.pins)
        assertEquals(original.originals, saved.messageNodes[1].selectedCandidate!!.originals)
        val output = sent.last().messages.flatMap { it.getTools() }.flatMap { it.output }.filterIsInstance<UIMessagePart.Text>()
        assertEquals(2, output.count { it.text.endsWith(":fresh") })
        assertTrue(output.any { "bulk-{\"old\":3}" in it.text })
        assertFalse(output.any { "bulk-{\"old\":1}" in it.text || "bulk-{\"old\":2}" in it.text })
        assertTrue("bulk-{\"old\":1}" in act(ContextAction.READ, 0).text)
        assertTrue("bulk-{\"old\":2}" in act(ContextAction.READ, 1).text)
        assertEquals(5, reads.size)
        assertEquals("compared", saved.currentMessages.last().toText().takeLast(8))
    }

    @Test fun `old foreground timeout cannot stop successor or pause its queue`() = fixture {
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        script = { _, n -> if (n == 1) first.await() else second.await(); text("done") }
        send("A")
        val old = service.observeExecution(a).filterNotNull().first().id
        first.complete(Unit); settle()
        send("B")
        val active = service.observeExecution(a).filterNotNull().first().id
        send("next")
        assertFalse(service.stopExecution(a, old))
        assertFalse(service.getInboxFlow(a).value.paused)
        assertEquals(active, service.observeExecution(a).first()?.id)
        assertTrue(service.stopExecution(a, active)); settle()
        assertTrue(service.getInboxFlow(a).value.paused)
        assertEquals(1, readQueue(a).size)
    }

    @Test fun `assignment crosses sessions and committed report alone resumes its sender`() = fixture {
        val port = service.collaboration
        port.confirm(port.prepare(a, mapOf("B" to b), "review and close", 3, 4))
        script = { request, n -> if (n == 1) listOf(call(ASSIGN_SESSION,
            """{"target":"B","task":"check","deliverable":"evidence"}""")) else text("${request.model}-result") }
        send("review"); settle()
        assertEquals("alpha", sent.first().model)
        assertEquals(1, sent.count { it.model == "beta" })
        assertEquals(3, sent.count { it.model == "alpha" })
        assertFalse(sent.first().body().contains("beta-result"))
        val order = rows.getValue(b).collaborationHistory().received.single()
        assertEquals(order, rows.getValue(a).collaborationHistory().reports.single().assignment)
        assertTrue(sent.last().body().contains("beta-result"))
        reopen()
        assertEquals(order, rows.getValue(a).collaborationHistory().reports.single().assignment)
        assertEquals(4, sent.size)
    }

    private suspend fun pauseMetadata() {
        send("private-marker")
        titleWaiting.await()
        suggestionStarted.await()
        service.observeRunningIds().first { it.isEmpty() }
        assertTrue(submittedTitle.isEmpty())
        assertEquals(listOf("private-marker, alpha-answer"), submittedSuggestion)
    }

    private suspend fun finishMetadata() {
        readyTitle.complete(Unit)
        releaseSuggestion.complete(Unit)
        settle()
        assertEquals(1, sent.size)
        assertEquals(1, submittedSuggestion.size)
        assertTrue(service.errors.value.isEmpty())
    }

    @Test fun `exclusion during title preparation prevents dispatch and drops the in-flight suggestion`() = fixture(metadata = true) {
        pauseMetadata()
        val initial = rows.getValue(a)
        val id = initial.messageNodes.first().selectedId
        val version = checkNotNull(ContextHistory(initial).statusFor(id)).version
        service.perform(a, ConversationAction.Context(ContextCommand(id, version, ContextAction.EXCLUDE)))
        val excluded = rows.getValue(a)
        assertTrue(id in excluded.contextState.excludedMessages)
        assertEquals(initial.messageNodes, excluded.messageNodes)
        assertEquals("alpha-answer", branch(excluded))
        finishMetadata()
        assertTrue(submittedTitle.isEmpty())
        assertTrue(savedTitle.isEmpty())
        assertTrue(savedSuggestion.isEmpty())
        val current = checkNotNull(service.getConversation(a))
        assertTrue(current.title.isBlank() && current.chatSuggestions.isEmpty())
    }

    @Test fun `pinning and moving a chat during preparation do not invalidate metadata`() = fixture(metadata = true) {
        pauseMetadata()
        service.toggleConversationPinned(a)
        service.moveConversationToFolder(a, folder)
        finishMetadata()
        assertEquals(listOf("private-marker, alpha-answer"), submittedTitle)
        assertEquals(listOf("title"), savedTitle)
        assertEquals(listOf("suggestion-from-private-marker"), savedSuggestion)
        val current = checkNotNull(service.getConversation(a))
        assertTrue(current.isPinned)
        assertEquals(folder, current.folderId)
        assertEquals(savedTitle.single(), current.title)
        assertEquals(savedSuggestion, current.chatSuggestions)
    }
}
