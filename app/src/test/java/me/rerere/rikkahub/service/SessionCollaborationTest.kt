package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.usageStorage
import java.io.File
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UserOrigin
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatRequestHost
import me.rerere.rikkahub.data.ai.FakeUsageRecordDAO
import me.rerere.rikkahub.data.ai.GeneratedMediaSaver
import me.rerere.rikkahub.data.ai.LiveTurn
import me.rerere.rikkahub.data.ai.LocalOptions
import me.rerere.rikkahub.data.ai.LocalResources
import me.rerere.rikkahub.data.ai.PendingTurnStart
import me.rerere.rikkahub.data.ai.chatInputs
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextManager
import me.rerere.rikkahub.data.ai.history.bodyRef
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.ai.tools.SESSION_STATE
import me.rerere.rikkahub.data.ai.tools.boundTo
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.context.personalInput
import me.rerere.rikkahub.data.ai.liveTurn
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.ai.regenerateScope
import me.rerere.rikkahub.data.ai.tools.local.buildDebugReadTool
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AttemptFailure
import me.rerere.rikkahub.data.model.AuthoredText
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.ExecutionStart
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.ModelAttempt
import me.rerere.rikkahub.data.model.ModelResponse
import me.rerere.rikkahub.data.model.PendingSupplement
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.data.model.addCandidate
import me.rerere.rikkahub.data.model.editMessage
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.model.replyNode
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.repository.HistoryDatabase
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Production factory, step preparation, model adapters, execution slots and SQLite. Replace
 * Android services and intercept all HTTP in memory, including handoff and OCR requests. */
class SessionCollaborationTest {
    private val model = Model("worker", contextLength = 128000, abilities = listOf(ModelAbility.TOOL))
    private val other = Model("replacement", abilities = listOf(ModelAbility.TOOL))
    private val ocr = Model("reader", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
    private val provider = ProviderSetting.OpenAI(apiKey = "test", models = listOf(model, other, ocr))
    private val role = Assistant(chatModelId = model.id, streamOutput = false)
    private var settings = Settings(ocrModelId = ocr.id, assistants = listOf(role), chatModelId = model.id, providers = listOf(provider))
    private val engine = TurnEngine { session, opening, outcome -> collaboration.settled(session, opening, outcome) }
    private lateinit var scope: CoroutineScope
    private lateinit var db: HistoryDatabase
    private lateinit var sessions: ConversationSessionManager
    private lateinit var collaboration: SessionCollaboration
    private lateinit var a: ConversationSession
    private lateinit var b: ConversationSession
    private lateinit var c: ConversationSession
    private val ConversationSession.chat get() = committed.value
    private val Conversation.answer get() = checkNotNull(replyNode?.selectedCandidate)
    private val requests = java.util.concurrent.ConcurrentHashMap<Uuid, MutableList<String>>()
    private val menus = java.util.concurrent.ConcurrentHashMap<Uuid, MutableList<List<String>>>()
    private var duringDiscovery: suspend (Uuid) -> Unit = {}
    private val clients = OkHttpClient()
    private var beforeResponse: (Uuid) -> Unit = {}
    private val received = mutableListOf<Pair<Uuid, TurnOutcome>>()
    private val receiverOutcomes get() = received.map { it.second }
    private var starts = 0
    private var workspaceKey: String? = null
    private var beforeStart: suspend () -> Unit = {}
    private var afterFence: suspend (Conversation) -> Unit = {}
    private var usage = ""
    private var managed: ControlledShell? = null
    private var shell = false
    private val imageHosts = mutableListOf<String>()
    private var beforeRead: () -> Unit = {}
    private var secondReceipt: ShellReceipt? = null
    private lateinit var receipt: ShellReceipt
    private var onLaunch: (ShellReceipt) -> Unit = {}
    private var onComplete: suspend (Uuid) -> Unit = {}
    private var script: (Uuid, Int) -> List<Pair<String, String>>? = { _, _ -> null }
    private var content: (Uuid, Int) -> String = { _, _ -> "done" }
    private var finishReason: (Uuid) -> String = { "stop" }
    private var orders = listOf("B")
    private var needsApproval = false
    private var debugEnabled = true
    private var effects = 0
    private var stateTools = false
    private var projectFile: File? = null
    private val inspected = mutableListOf<Pair<Uuid, String>>()
    private fun text(value: String) = listOf(UIMessagePart.Text(value))

    private fun factory(session: ConversationSession): ChatRequestFactory {
        val client = clients.newBuilder().addInterceptor { chain ->
            val body = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            val json = JsonInstant.parseToJsonElement(body).jsonObject
            if (json["model"]?.jsonPrimitive?.content == ocr.modelId) imageHosts += chain.request().url.host
            val names = json["tools"]?.jsonArray.orEmpty().map {
                it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content
            }
            val sent = requests.getOrPut(session.id) { mutableListOf() }
            sent.add(body)
            menus.getOrPut(session.id) { mutableListOf() }.add(names)
            val calls = script(session.id, sent.size) ?: when {
                sent.size > 1 -> emptyList()
                session === a && ASSIGN_SESSION in names -> orders.map { target ->
                    ASSIGN_SESSION to """{"target":"$target","task":"same","deliverable":"test result"}"""
                }
                needsApproval && "write" in names -> List(2) { "write" to "{}" }
                else -> emptyList()
            }
            val output = if (calls.isEmpty()) "\"content\":${JsonInstant.encodeToString(content(session.id, sent.size))}" else calls.mapIndexed { index, (name, args) ->
                val arguments = JsonInstant.encodeToString(args)
                val id = if (name == ASSIGN_SESSION) "same-provider-id" else "call-$index"
                """{"id":"$id","type":"function","function":{"name":"$name","arguments":$arguments}}"""
            }.joinToString(prefix = "\"tool_calls\":[", postfix = "]")
            beforeResponse(session.id)
            val finish = if (calls.isEmpty()) finishReason(session.id) else "tool_calls"
            val response = """{"id":"test",${usage}"choices":[{"index":0,"message":{"role":"assistant",$output},"finish_reason":"$finish"}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val manager = ProviderManager(client, null) { _, _ -> error("not an account") }
        return ChatRequestFactory(manager::getProviderByType, usageStorage(FakeUsageRecordDAO(), scope), AppRequestMeter, object : ChatRequestHost {
            override fun prompt(binding: me.rerere.rikkahub.data.ai.LocalTurnBinding, nickname: String) =
                me.rerere.rikkahub.data.ai.SystemPromptVariables(binding.role.name, binding.target.model.displayName,
                    "today", "test", "UTC", "offline", "none", nickname)
            override fun invalidSummary() = "invalid summary"
            override fun render(document: UIMessagePart.Document, file: java.io.File,
                spec: me.rerere.rikkahub.data.ai.transformers.VisualBookSpec, progress: (String) -> Unit) = error("no book")
            override val media = GeneratedMediaSaver { error("no generated images") }
            override suspend fun memory(id: String) = error("no memory")
            override suspend fun options(inputs: LocalOptions, chat: Conversation, switchable: Boolean, executing: Boolean) =
                chat.options(inputs, switchable, ToolEnvironment()).also { duringDiscovery(chat.id) }
            override suspend fun tools(
                resources: LocalResources, scope: LocalTurnScope, options: ConversationOptions, conversationId: Uuid,
                live: LiveTurn, currentHandoff: suspend () -> JsonObject, currentHistory: () -> Pair<ContextHistory, Uuid?>,
            ) = listOfNotNull(
                if (stateTools) scope.toolBinding(SESSION_STATE).let { key ->
                    scope.sessionState.definition(key, current = currentHistory).boundTo(key) {
                        live().let { (resources, chat) -> scope.requestCurrent(resources, chat) }
                    }
                } else null,
                if (shell) Tool("workspace_shell", "start a background command") { args ->
                    val task = if (args.jsonObject["second"] != null) "build-2" else "build-1"
                    val launched = checkNotNull(CollaborationShell.claim(task))
                    if (task == "build-2") secondReceipt = launched else receipt = launched
                    onLaunch(launched)
                    text(task)
                } else null,
                if (shell) Tool("workspace_shell_output", "read the exit") {
                    beforeRead()
                    receipt.consumed()
                    text("build-1 failed")
                } else null,
                Tool("write", "local effect", needsApproval = { true }) {
                    effects++
                    projectFile?.writeText("artifact-v$effects")
                    text("ok")
                },
                projectFile?.let { file -> Tool("inspect", "read actual artifact") {
                    val value = file.readText()
                    inspected += conversationId to value
                    text(value)
                } },
                if (debugEnabled) buildDebugReadTool { error("no diagnostic read") } else null,
            ) + managed?.tools(conversationId).orEmpty()
        })
    }

    private fun installRuntime() {
        val store = object : ConversationStore by db.store {
            override suspend fun write(request: ConversationWrite): Conversation {
                val saved = db.store.write(request)
                afterFence(saved)
                return saved
            }
        }
        sessions = ConversationSessionManager(scope, store, { Conversation.ofId(it) },
            { session, _ -> scope.launch { collaboration.dispatch(session) } },
            onHistoryChange = { before, after -> collaboration.historyChanged(before, after) })
        collaboration = SessionCollaboration(sessions,
            loadExisting = { session -> session.initialize(load = { db.repo.getConversationById(session.id) }) },
            resources = { settings.localResources(it) }, workspace = {
                workspaceKey?.let { CollaborationWorkspace(it, "worktree", listOf("workspace_shell")) }
            },
            launchJob = { _, body -> scope.launch(start = CoroutineStart.LAZY) { body() } },
            runReceived = { session, saved, guard ->
                if (saved.turnAccess().origin is InputOrigin.Assignment) {
                    starts++
                    beforeStart()
                }
                received += session.id to run(session, confirmed = saved, guard = guard)
            },
        )
    }

    private lateinit var runCurrentTasks: () -> Unit
    private fun fixture(block: suspend () -> Unit) = runTest {
        runCurrentTasks = { testScheduler.runCurrent() }
        scope = backgroundScope
        HistoryDatabase().use { database ->
            db = database
            db.create()
            installRuntime()
            suspend fun open(): ConversationSession {
                val draft = settings.newConversation(Uuid.random(), role.id, null)
                val session = sessions.acquire(draft.id)
                session.initialize(load = { null }, create = { draft })
                session.retainDraft()
                return session
            }
            a = open(); b = open(); c = open()
            a.commitQueuedMessage(QueuedMessage(parts = text("private context"), answer = false))
            a.commitQueuedMessage(QueuedMessage(parts = text("same")))
            block()
        }
    }

    private suspend fun allow(limit: Int = 2, wakes: Int = limit) = collaboration.confirm(collaboration.prepare(a.id,
        mapOf("B" to b.id, "C" to c.id), "verify; stop after tests", limit, wakes))

    private suspend fun send(): TurnOutcome {
        val existing = listOfNotNull(b.getJob(), c.getJob())
        val result = scope.async(start = CoroutineStart.LAZY) { run(a) }
        a.setJob(result)
        val outcome = result.await()
        listOfNotNull(b.getJob(), c.getJob()).filterNot { it in existing }.forEach { it.join() }
        return outcome
    }

    private suspend fun run(
        session: ConversationSession, claim: ReplyClaim? = null, confirmed: Conversation? = null,
        guard: PendingTurnStart? = null, regenerate: Uuid? = null,
    ) = engine.runTurn(session, Uuid.random().toString(), claim = claim, confirmed = confirmed, regenerateNodeId = regenerate) { chat ->
        val access = chat.turnAccess(regenerate = regenerate, claim = claim,
            grantAtStart = collaboration.directorGrant(session.id))
        val factory = factory(session)
        val turn = factory.createContext(settings.chatInputs(chat), chat,
            live = { settings.liveTurn(session.chat, checkNotNull(chat.config)) }, replyId = { session.replyMessageId.value },
            allowDelegation = access.canDirect, pendingStart = guard)
        val tools = collaboration.executors(session, access, turn).tools
        val maintenance = SessionContext(session.contextPort(), turn, { bound, messages, prompt, trace ->
            factory.generateCompressionSummary(bound, messages, prompt, trace)
        }, "compressing")
        PreparedTurn(LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
            factory.createAgent(turn, history, session.processingStatus, prepareContext = maintenance::prepare,
                executorTools = tools, takePendingParts = session.inbox::takeNotices, validateBudget = maintenance::validateBudget)
        }, resumeTarget = turn.resumeTarget(tools), onDurableStep = maintenance::onDurableStep,
            onCompleted = { onComplete(session.id) })
    }

    @Test fun `worker cannot borrow the approved next model during tool discovery`() = fixture {
        a.update { it.choose(settings, ConversationAction.Configure(other.id)) }
        allow()
        a.update { it.choose(settings, ConversationAction.Configure(model.id)) }
        duringDiscovery = { if (it == a.id) a.update { chat -> chat.choose(settings, ConversationAction.Configure(other.id)) } }
        assertEquals(TurnOutcome.Completed, send())
        assertEquals(model.id, a.chat.answer.originals.filterIsInstance<ExecutionStart>().single().source.modelId)
        assertTrue("\"worker\"" in requests.getValue(a.id).first())
        assertFalse(ASSIGN_SESSION in menus.getValue(a.id).first())
        assertNull(requests[b.id])
        assertTrue(db.reopen(b.id).messageNodes.isEmpty())
    }

    @Test fun `authorized worker retains its route through next model and search edits`() = fixture {
        allow()
        duringDiscovery = { if (it == a.id) a.update { chat ->
            chat.choose(settings, ConversationAction.Configure(other.id, web = true))
        } }
        assertEquals(TurnOutcome.Completed, send())
        assertEquals(other.id, a.chat.config!!.modelId)
        assertEquals(model.id, a.chat.answer.originals.filterIsInstance<ExecutionStart>().single().source.modelId)
        assertEquals(LocalResult.Outcome.SUCCESS, a.chat.answer.calls.values.single().result?.outcome)
        assertEquals(1, requests.getValue(b.id).size)
    }

    @Test fun `next model selected after HTTP leaves authorized in-flight dispatch intact`() = fixture {
        allow()
        beforeResponse = { id ->
            if (id == a.id) {
                beforeResponse = {}
                a.update { it.choose(settings, ConversationAction.Configure(other.id)) }
            }
        }
        assertEquals(TurnOutcome.Completed, send())
        assertEquals(other.id, a.chat.config!!.modelId)
        assertEquals(LocalResult.Outcome.SUCCESS, a.chat.answer.calls.values.single().result?.outcome)
        assertEquals(1, requests.getValue(b.id).size)
    }

    @Test fun `disabling only the source connection after its dispatch checkpoint still refuses delivery`() = fixture {
        val independent = ProviderSetting.OpenAI(apiKey = "test-b", models = listOf(other))
        val source = provider.copy(models = listOf(model, ocr))
        settings = settings.copy(providers = listOf(source, independent))
        b.update { it.choose(settings, ConversationAction.Configure(other.id)) }
        allow()
        afterFence = { saved ->
            if (saved.id == a.id && saved.replyNode?.selectedCandidate?.calls?.values?.any { it.unknown } == true) {
                afterFence = {}
                settings = settings.copy(providers = listOf(source.copy(enabled = false), independent))
            }
        }
        assertTrue(send() is TurnOutcome.Failed)
        assertEquals(other.id, settings.localResources(b.chat).target?.model?.id)
        assertEquals(LocalResult.Outcome.FAILED, a.chat.answer.calls.values.single().result?.outcome)
        assertEquals(1, requests.getValue(a.id).size)
        assertEquals(0, starts)
        assertTrue(db.reopen(b.id).messageNodes.isEmpty())
    }

    @Test fun `revocation inside receiver discovery is visible before reserving an execution`() = fixture {
        val grant = allow()
        duringDiscovery = { if (it == b.id) collaboration.revoke(a.id, grant) }
        assertEquals(TurnOutcome.Completed, send())
        val failure = receiverOutcomes.single() as TurnOutcome.Failed
        assertEquals("context", failure.stage)
        assertTrue(failure.error.message.orEmpty().contains("authorization expired"))
        assertTrue(b.generationFailure.value is TurnFailure)
        assertTrue(b.inbox.state.value.paused)
        assertNull(requests[b.id])
        assertEquals(1, db.reopen(b.id).messageNodes.size)
    }

    @Test fun `revoking after first main dispatch cannot cancel independent target work`() = fixture {
        val grant = allow()
        beforeResponse = { if (it == b.id) collaboration.revoke(a.id, grant) }
        assertEquals(TurnOutcome.Completed, send())
        assertEquals(1, requests.getValue(b.id).size)
        assertEquals("done", db.reopen(b.id).replyNode!!.currentMessage.toText())
    }

    private fun onReceiverStart(action: () -> Unit) {
        afterFence = { saved ->
            if (saved.id == b.id && saved.replyNode?.selectedCandidate?.originals?.lastOrNull() is ExecutionStart) {
                afterFence = {}
                action()
            }
        }
    }

    private suspend fun withImage(revoke: Boolean, betweenImages: Boolean = false, rerouted: Boolean = false) {
        val image = File.createTempFile("work-order", ".png")
        val second = File.createTempFile("second-page", ".png")
        try {
            image.writeBytes(java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aNmQAAAAASUVORK5CYII="))
            image.copyTo(second, overwrite = true)
            val pages = listOf(image, second).map { UIMessagePart.Image(it.toURI().toString()) }
            b.commitQueuedMessage(QueuedMessage(parts = pages, answer = false))
            val grant = allow()
            if (betweenImages) beforeResponse = { if (it == b.id) collaboration.revoke(a.id, grant) }
            else if (revoke) onReceiverStart { collaboration.revoke(a.id, grant) }
            assertEquals(TurnOutcome.Completed, send())
            assertEquals(LocalResult.Outcome.SUCCESS, a.chat.answer.calls.values.single().result?.outcome)
            val sent = requests[b.id].orEmpty()
            if (revoke || rerouted) {
                assertEquals("OCR hosts: $imageHosts", if (betweenImages) 1 else 0, sent.size)
                assertTrue(receiverOutcomes.single() is TurnOutcome.Failed)
            } else {
                assertEquals(3, sent.size)
                assertTrue(sent.take(2).all { "\"reader\"" in it })
                assertEquals(2, imageHosts.size)
                assertTrue("image_file_ocr" in sent.last())
            }
        } finally {
            image.delete()
            second.delete()
        }
    }

    @Test fun `image in existing target invokes OCR then worker while authorized`() = fixture { withImage(false) }
    @Test fun `revoking during execution start blocks OCR as well as main HTTP`() = fixture { withImage(true) }

    @Test fun `revocation on first OCR response prevents second OCR and main HTTP`() = fixture {
        withImage(revoke = true, betweenImages = true)
    }

    private enum class Revoke { NEVER, EXECUTION_START, HANDOFF_RESERVATION }

    private suspend fun withHandoff(revoke: Revoke) {
        debugEnabled = false // same tool schema on both sides of the usage observation
        val history = (0..1).fold(b.chat) { chat, i ->
            val answer = AuthoredText(MessageRole.ASSISTANT, text(if (i == 0) "证".repeat(24000) else "近".repeat(5000)))
            chat.appendOpening(QueuedMessage(parts = text("question $i")))
                .addCandidate(Uuid.random(), HistoryCandidate(answer.id, null, listOf(answer)))
        }
        // Automatic paid maintenance requires a real reported input for this route, not just
        // a large local estimate. Warm up via the same factory and retain its measured observation.
        b.update { history.appendOpening(QueuedMessage(parts = text("recent check"))) }
        b.flush()
        usage = """"usage":{"prompt_tokens":30000,"completion_tokens":1,"total_tokens":30001},"""
        assertEquals(TurnOutcome.Completed, run(b))
        usage = ""
        assertNotNull(b.inputObservation)
        requests.remove(b.id)
        b.update { chat -> chat.copy(contextState = chat.contextState.copy(
            policy = ConversationContextPolicy(triggerTokens = 9000, keepRecentAgentSteps = 1))) }
        b.flush()
        allow()
        when (revoke) {
            Revoke.NEVER -> Unit
            Revoke.EXECUTION_START -> onReceiverStart { collaboration.forget(a.id) }
            Revoke.HANDOFF_RESERVATION -> afterFence = { saved ->
                if (saved.id == b.id && saved.contextState.lastUnproductiveSource != null) {
                    afterFence = {}
                    collaboration.forget(b.id)
                }
            }
        }
        assertEquals(TurnOutcome.Completed, send())
        assertEquals(LocalResult.Outcome.SUCCESS, a.chat.answer.calls.values.single().result?.outcome)
        val sent = requests[b.id].orEmpty()
        if (revoke != Revoke.NEVER) {
            assertEquals(0, sent.size)
            assertEquals(revoke == Revoke.HANDOFF_RESERVATION, b.chat.contextState.lastUnproductiveSource != null)
            assertTrue(receiverOutcomes.single() is TurnOutcome.Failed)
        } else {
            assertEquals(2, sent.size)
            assertTrue("Generate an internal context handoff" in sent.first())
            assertFalse("Generate an internal context handoff" in sent.last())
        }
    }

    @Test fun `existing long target sends automatic handoff before main while authorized`() = fixture { withHandoff(Revoke.NEVER) }
    @Test fun `forgetting during execution start blocks handoff as well as main HTTP`() = fixture { withHandoff(Revoke.EXECUTION_START) }
    @Test fun `revocation while reserving the actual summary stops its HTTP request`() = fixture {
        withHandoff(Revoke.HANDOFF_RESERVATION)
    }

    @Test fun `one opening original per local call and no recursive authority on either approval turn`() = fixture {
        val turn = factory(a).createContext(settings.chatInputs(a.chat), a.chat,
            live = { settings.liveTurn(a.chat, checkNotNull(a.chat.config)) })
        assertFalse(collaboration.executors(a, a.chat.turnAccess(), turn).tools.any { it.name == ASSIGN_SESSION })
        val grant = allow()
        collaboration.confirm(collaboration.prepare(b.id, mapOf("C" to c.id), "independent task", 1))
        needsApproval = true
        assertEquals(TurnOutcome.Completed, send())
        val call = a.chat.answer.calls.values.single()
        assertEquals(LocalResult.Outcome.SUCCESS, call.result?.outcome)
        assertTrue(ASSIGN_SESSION in menus.getValue(a.id).first())
        val question = b.chat.messageNodes.first().selectedCandidate!!
        val origin = question.inputOrigin as InputOrigin.Assignment
        assertEquals(grant, origin.grantId)
        assertEquals(a.id, origin.sender)
        assertEquals(a.chat.answer.id, origin.reply)
        assertEquals(call.dispatch!!.executionId, origin.execution)
        assertEquals(call.declaration.id, question.id)
        assertEquals(b.id, origin.receiver)
        val input = question.originals.single() as HistoryInput
        assertTrue(runCatching { PendingSupplement(input, Uuid.random()) }.isFailure)
        val row = ContextHistory(b.chat).byId.getValue(input.id)
        assertFalse(row.personalInput)
        assertEquals(UserOrigin.ASSIGNMENT, row.originalSite!!.origin)
        assertTrue("private context" !in requests.getValue(b.id).single())
        assertNull(requests[c.id])
        val (first, second) = b.chat.pendingToolCalls
        assertTrue(engine.resolveToolApproval(b, first.approvalId, ToolApprovalState.Approved) { error("too early") })
        assertEquals(0, effects)
        assertEquals(1, requests.getValue(b.id).size)
        assertTrue(engine.resolveToolApproval(b, second.approvalId, ToolApprovalState.Approved) {
            assertEquals(TurnOutcome.Completed, run(b, it))
        })
        assertFalse(engine.resolveToolApproval(b, second.approvalId, ToolApprovalState.Approved) { error("twice") })
        assertEquals(2, effects)
        assertEquals(2, requests.getValue(b.id).size)
        assertTrue(menus.getValue(b.id).all { it == listOf("write") })
        val restored = db.reopen(b.id)
        assertEquals(2, restored.answer.originals.filterIsInstance<ExecutionStart>().size)
        assertEquals(origin, restored.turnAccess().origin)
        assertFalse(restored.turnAccess(regenerate = restored.replyNode!!.id).canDirect)
        assertEquals(1, restored.messageNodes.count { it.selectedId == origin.call })
        assertTrue(db.repo.readQueue(b.id).isEmpty())
    }

    @Test fun `aliases are limited to this grant and one cumulative dispatch across targets`() = fixture {
        orders = listOf("not-listed", "C", "B")
        allow(1)
        assertEquals(TurnOutcome.Completed, send())
        assertEquals(1, requests.getValue(c.id).size)
        assertNull(requests[b.id])
        assertEquals(1, starts)
        val issuing = a.chat.messageNodes[2].selectedCandidate!!
        assertEquals(1, issuing.calls.values.count { it.result?.outcome == LocalResult.Outcome.SUCCESS })
    }

    @Test fun `restored paused queue and live work cannot be bypassed or replaced`() = fixture {
        allow()
        b.enqueuePersonal(QueuedInput(Uuid.random(), text("queued"), true))
        b.inbox.pause()
        val active = Job()
        c.setJob(active)
        orders = listOf("B", "C")
        assertEquals(TurnOutcome.Completed, send())
        assertTrue(active.isActive)
        active.cancel()
        assertTrue(b.inbox.state.value.paused)
        assertEquals("queued", db.repo.readQueue(b.id).single().parts.single().let { (it as UIMessagePart.Text).text })
        assertEquals(0, starts)
        assertTrue(a.chat.answer.calls.values.all { it.result?.outcome == LocalResult.Outcome.FAILED })
    }

    @Test fun `waiting for target approvals holds no sender slot and cannot be displaced by more work`() = fixture {
        allow()
        needsApproval = true
        assertEquals(TurnOutcome.Completed, send())
        val waiting = b.chat.pendingToolCalls
        assertEquals(2, waiting.size)
        assertNull(b.getJob())
        assertNull(a.getJob())
        requests.remove(a.id)
        a.commitQueuedMessage(QueuedMessage(parts = text("a new assignment")))
        // A fresh personal topic cannot borrow the original scope. Even a new grant cannot
        // take over B while the first order still has approvals outstanding.
        allow()
        assertEquals(TurnOutcome.Completed, send())
        assertEquals(LocalResult.Outcome.FAILED, a.chat.answer.calls.values.single().result?.outcome)
        assertEquals(waiting, b.chat.pendingToolCalls)
        assertEquals(1, starts)
        assertEquals(0, effects)
    }

    @Test fun `busy target neither queues nor charges and next alias gets the remaining dispatch`() = fixture {
        allow(1)
        b.enqueuePersonal(QueuedInput(Uuid.random(), text("queued"), true))
        orders = listOf("B", "C")
        assertEquals(TurnOutcome.Completed, send())
        assertEquals(1, db.repo.readQueue(b.id).size)
        assertNull(requests[b.id])
        assertEquals(1, requests.getValue(c.id).size)
    }

    @Test fun `the same dispatch cannot commit another opening even after releasing the target slot`() = fixture {
        allow()
        assertEquals(TurnOutcome.Completed, send())
        val input = b.chat.messageNodes.first().selectedCandidate!!.originals.single() as HistoryInput
        val replay = QueuedMessage(id = input.id, parts = input.parts, assignment = input.origin as InputOrigin.Assignment)
        var reserved = false
        val job = scope.async(start = CoroutineStart.LAZY) {
            runCatching { b.commitAssignment(replay) { reserved = true } }.exceptionOrNull()
        }
        b.setJob(job)
        assertTrue(job.await() is me.rerere.ai.core.ToolFailure)
        assertFalse(reserved)
        drain()
        assertEquals(1, db.reopen(b.id).messageNodes.count { it.selectedId == input.id })
        assertEquals(1, starts)
        assertEquals(1, a.chat.reports.size)
    }

    @Test fun `blank target cannot silently inherit a missing or replaced workspace`() = fixture {
        b.update { it.copy(config = it.config!!.copy(workspaceId = Uuid.random())) }
        b.flush()
        assertTrue(runCatching { allow() }.isFailure)
        workspaceKey = "first"
        allow()
        workspaceKey = "replacement"
        assertEquals(TurnOutcome.Completed, send())
        assertTrue(a.chat.collaborationHistory().outgoing.single().rejected)
        assertEquals(LocalResult.Outcome.FAILED, a.chat.answer.calls.values.single().result?.outcome)
        assertTrue(db.reopen(b.id).messageNodes.isEmpty())
        assertEquals(0, starts)
    }

    @Test fun `deleted target is not re-created even when its old session is still cached`() = fixture {
        allow()
        b.replace(Conversation.ofId(b.id), existsInDatabase = false) { old ->
            db.repo.deleteConversationRecord(checkNotNull(old))
        }
        assertEquals(TurnOutcome.Completed, send())
        assertEquals(LocalResult.Outcome.FAILED, a.chat.answer.calls.values.single().result?.outcome)
        assertNull(db.repo.getConversationById(b.id))
        assertEquals(0, starts)
    }

    @Test fun `changed selection and missing or transient drafts are not eligible`() = fixture {
        val missing = Uuid.random()
        assertTrue(runCatching { collaboration.prepare(a.id, mapOf("X" to missing), "test", 1) }.isFailure)
        assertNull(db.repo.getConversationById(missing))
        val proposal = collaboration.prepare(a.id, mapOf("B" to b.id), "test", 1)
        b.update { it.choose(settings, ConversationAction.Configure(other.id)) }
        assertTrue(runCatching { collaboration.confirm(proposal) }.isFailure)
        allow()
        b.update { it.choose(settings, ConversationAction.Configure(model.id)) }
        assertEquals(TurnOutcome.Completed, send())
        assertEquals(0, starts)
        assertTrue(db.reopen(b.id).messageNodes.isEmpty())
    }

    @Test fun `revocation during source dispatch SQL defeats even a fresh grant for the same pair`() = fixture {
        val old = allow()
        afterFence = { saved ->
            if (saved.id == a.id && saved.replyNode?.selectedCandidate?.calls?.values?.any { it.unknown } == true) {
                afterFence = {}
                collaboration.revoke(a.id, old)
                allow()
            }
        }
        assertEquals(TurnOutcome.Completed, send())
        assertEquals(0, starts)
        assertTrue(db.reopen(b.id).messageNodes.isEmpty())
    }

    @Test fun `revocation after durable acceptance but before start launches no target request`() = fixture {
        val grant = allow()
        beforeStart = { collaboration.revoke(a.id, grant) }
        assertEquals(TurnOutcome.Completed, send())
        assertEquals(LocalResult.Outcome.SUCCESS, a.chat.answer.calls.values.single().result?.outcome)
        assertNull(requests[b.id])
        assertEquals(grant, (db.reopen(b.id).messageNodes.first().selectedCandidate!!.inputOrigin as InputOrigin.Assignment).grantId)
    }

    @Test fun `revocation during receiver first attempt checkpoint closes last dispatch gate`() = fixture {
        val grant = allow()
        afterFence = { saved ->
            if (saved.id == b.id && saved.replyNode?.selectedCandidate?.originals?.any {
                    it is ModelAttempt
                } == true) collaboration.revoke(a.id, grant)
        }
        assertEquals(TurnOutcome.Completed, send())
        assertEquals(LocalResult.Outcome.SUCCESS, a.chat.answer.calls.values.single().result?.outcome)
        assertNull(requests[b.id])
        assertEquals(grant, (db.reopen(b.id).turnAccess().origin as InputOrigin.Assignment).grantId)
    }

    @Test fun `source fence rejected by SQLite never visits a receiver`() = fixture {
        allow()
        db.sql("""CREATE TEMP TRIGGER fail_before BEFORE INSERT ON history_original
            WHEN instr(NEW.payload, '"dispatch"') > 0 BEGIN SELECT RAISE(ABORT, 'fence'); END""")
        assertTrue(send() is TurnOutcome.Failed)
        assertNull(a.chat.answer.calls.values.single().dispatch)
        assertEquals(0, starts)
        assertTrue(db.reopen(b.id).messageNodes.isEmpty())
    }

    @Test fun `receiver SQL rollback creates neither input nor model request`() = fixture {
        allow()
        db.sql("""CREATE TEMP TRIGGER fail_input BEFORE INSERT ON history_original
            WHEN NEW.conversation_id = '${b.id}' BEGIN SELECT RAISE(ABORT, 'input'); END""")
        assertTrue(send() is TurnOutcome.Failed)
        assertTrue(a.chat.answer.calls.values.single().unknown)
        val live = collaboration.observe(a.id).first()
        assertEquals(WorkPhase.UNCONFIRMED, live.work.single().phase)
        val query = a.chat.collaborationHistory().query(live)
        assertEquals(1, query.outgoing.size)
        assertTrue(db.repo.assignmentReceipts(setOf(query.outgoing.single().call)).isEmpty())
        assertTrue(b.chat.messageNodes.isEmpty())
        assertTrue(db.reopen(b.id).messageNodes.isEmpty())
        assertEquals(0, starts)
    }

    @Test fun `lost source receipt after receiver commit cannot replay a work order on restart`() = fixture {
        allow()
        db.sql("""CREATE TEMP TRIGGER lose_receipt BEFORE INSERT ON history_original
            WHEN NEW.conversation_id = '${a.id}' AND instr(NEW.payload, 'Accepted by') > 0
            BEGIN SELECT RAISE(ABORT, 'receipt'); END""")
        assertTrue(send() is TurnOutcome.Failed)
        val sender = db.reopen(a.id)
        val call = sender.answer.calls.values.single()
        assertTrue(call.unknown && !call.open)
        val history = sender.collaborationHistory()
        val site = history.unresolved.single()
        val receipts = db.repo.assignmentReceipts(setOf(site.call))
        val order = receipts.single()
        assertTrue(site.matches(order))
        assertFalse(site.matches(order.copy(branch = "other")))
        val stale = CollaborationSnapshot(work = listOf(WorkView(order, WorkPhase.UNCONFIRMED)))
        val matched = history.query(stale).resolve(receipts, emptyList())
        assertEquals(WorkView(order, WorkPhase.VERIFY), history.records(stale, matched).single())
        assertEquals(WorkView(order, WorkPhase.VERIFY), history.records(CollaborationSnapshot(), matched).single())
        assertEquals(1, db.repo.getConversationById(b.id)!!.messageNodes.count { it.selectedId == call.declaration.id })
        assertEquals(1, starts)
        assertEquals(1, requests.getValue(b.id).size)
    }

    private suspend fun drain() {
        repeat(12) {
            runCurrentTasks()
            val active = sessions.snapshot().mapNotNull { it.getJob() }
            if (active.isEmpty()) return
            active.forEach { it.join() }
        }
        error("Unexpected automatic loop")
    }

    private val Conversation.reports get() = messageNodes.mapNotNull {
        it.selectedCandidate?.originals?.singleOrNull() as? HistoryInput
    }.filter { it.origin is InputOrigin.Report }
    private val Conversation.order get() = messageNodes.mapNotNull {
        it.selectedCandidate?.inputOrigin as? InputOrigin.Assignment
    }.last()

    @Test fun `worker returns only final visible text once and director closes after a repair`() = fixture {
        allow(2, 3)
        script = { id, step -> when {
            id == a.id && step == 3 -> listOf(ASSIGN_SESSION to """{"target":"B","task":"repair","deliverable":"fixed"}""")
            id == a.id && step == 5 -> listOf(END_COLLABORATION to """{"conclusion":"checked"}""")
            else -> null
        } }
        content = { id, step -> if (id == b.id) "worker-final-$step" else "done" }
        assertEquals(TurnOutcome.Completed, send())
        drain()
        val reports = a.chat.reports
        assertEquals(2, reports.size)
        assertEquals(2, reports.map { (it.origin as InputOrigin.Report).assignment.call }.distinct().size)
        assertEquals(2, requests.getValue(b.id).size)
        val sent = requests.getValue(a.id)
        assertEquals(6, sent.size)
        assertTrue("worker-final-1" !in sent[1] && "worker-final-1" in sent[2])
        assertTrue("worker-final-2" !in sent[3] && "worker-final-2" in sent[4])
        assertTrue(ASSIGN_SESSION in menus.getValue(a.id)[2])
        assertFalse(ASSIGN_SESSION in menus.getValue(a.id)[4])
        assertTrue(a.chat.answer.calls.values.single().result?.outcome == LocalResult.Outcome.SUCCESS)
        assertTrue(reports.all { !ContextHistory(a.chat).byId.getValue(it.id).personalInput })
        val restored = db.reopen(a.id)
        assertEquals(reports, restored.reports)
        assertEquals(b.chat.answer.id, (reports.last().origin as InputOrigin.Report).result!!.reply)
        assertFalse(restored.turnAccess().canDirect)
        assertTrue(db.repo.readQueue(a.id).isEmpty())
        assertTrue(db.repo.readQueue(b.id).isEmpty())
    }

    @Test fun `report waits for the source execution and does not mix with a step or an approval`() = fixture {
        allow()
        script = { id, step -> if (id == a.id && step == 2) listOf("write" to "{}") else null }
        content = { id, _ -> if (id == b.id) "worker-finished" else "ok" }
        assertTrue(send() is TurnOutcome.AwaitingApproval)
        drain()
        assertTrue(a.chat.reports.isEmpty())
        assertTrue(a.inbox.state.value.items.isEmpty())
        val approval = a.chat.pendingToolCalls.single()
        val resume = scope.async(start = CoroutineStart.LAZY) {
            engine.resolveToolApproval(a, approval.approvalId, ToolApprovalState.Approved) { run(a, it) }
        }
        a.setJob(resume)
        assertTrue(resume.await())
        drain()
        val sent = requests.getValue(a.id)
        assertEquals(4, sent.size)
        assertTrue(sent.take(3).none { "worker-finished" in it })
        assertTrue("worker-finished" in sent.last())
        assertEquals(1, a.chat.reports.size)
    }

    @Test fun `post processing failure cannot replace a durable result or send a duplicate`() = fixture {
        allow()
        onComplete = { if (it == b.id) error("title failed") }
        send()
        drain()
        // Both the worker and the director receiving its one report use runReceived.
        assertEquals(2, received.size)
        assertEquals(setOf(b.id to TurnOutcome.Completed, a.id to TurnOutcome.Completed), received.toSet())
        assertFalse(b.inbox.state.value.paused)
        assertNull(b.generationFailure.value)
        val report = a.chat.reports.single()
        assertTrue((report.parts.single() as UIMessagePart.Text).text.endsWith("done"))
        collaboration.settled(b, b.chat.order.call, TurnOutcome.Completed)
        drain()
        assertEquals(3, requests.getValue(a.id).size)
        assertEquals(1, db.reopen(a.id).reports.size)
    }

    @Test fun `rollback of report delivery never sends and duplicate callbacks never retry it`() = fixture {
        allow()
        db.sql("""CREATE TEMP TRIGGER reject_report BEFORE INSERT ON history_original
            WHEN NEW.conversation_id = '${a.id}' AND instr(NEW.payload, 'Work report for receipt') > 0
            BEGIN SELECT RAISE(ABORT, 'report'); END""")
        send()
        drain()
        db.sql("DROP TRIGGER reject_report")
        collaboration.settled(b, b.chat.order.call, TurnOutcome.Completed)
        drain()
        assertEquals(2, requests.getValue(a.id).size)
        assertEquals(1, collaboration.issues(a.id).size)
        assertTrue(db.reopen(a.id).reports.isEmpty())
    }

    @Test fun `revocation inside report SQL preserves exactly one report without starting a model`() = fixture {
        val grant = allow()
        afterFence = { if (it.id == a.id && it.reports.isNotEmpty()) collaboration.revoke(a.id, grant) }
        send()
        drain()
        val restored = db.reopen(a.id)
        assertEquals(1, restored.reports.size)
        assertEquals(2, requests.getValue(a.id).size)
        assertEquals(restored.reports.single().id, restored.messageNodes.last().selectedId)
        assertFalse(restored.turnAccess().canDirect)
        allow()
        collaboration.settled(b, b.chat.order.call, TurnOutcome.Completed)
        assertNull(collaboration.dispatch(a))
        val turn = factory(a).createContext(settings.chatInputs(restored), restored,
            live = { settings.liveTurn(a.chat, checkNotNull(restored.config)) })
        val access = restored.turnAccess(grantAtStart = collaboration.directorGrant(a.id))
        assertFalse(collaboration.executors(a, access, turn).tools.any { it.name == ASSIGN_SESSION })
    }

    @Test fun `limited answer identifies truncation not a completed report`() = fixture {
        allow()
        finishReason = { if (it == b.id) "length" else "stop" }
        content = { id, _ -> if (id == b.id) "partial-private" else "ok" }
        send()
        drain()
        assertEquals(1, requests.getValue(b.id).size)
        val report = (a.chat.reports.single().parts.single() as UIMessagePart.Text).text
        assertTrue(report, "TRUNCATED" in report && "partial-private" !in report)
        val saved = db.reopen(b.id)
        assertEquals("partial-private", saved.replyNode!!.currentMessage.toText())
        assertTrue(saved.answer.originals.filterIsInstance<ModelResponse>().single().outputLimit)
    }

    private val exited = UIMessagePart.Notice("build", "CI-EXIT-1 log for B ONLY")
    private fun waitForBuild(read: Boolean = false, register: Boolean = true, task: String = "build-1") {
        shell = true
        script = { id, step -> when {
            id != b.id -> null
            step == 1 -> listOf("workspace_shell" to "{}")
            step == 2 && register -> listOf(WAIT_BACKGROUND to """{"task_id":"$task","version":"abc123 run 48"}""")
            step == 3 && read -> listOf("workspace_shell_output" to "{}")
            else -> emptyList()
        } }
        content = { id, step -> when {
            id != b.id -> "done"
            step <= 3 -> "worker progress, not verified"
            else -> "checked run 48: failed"
        } }
    }

    private suspend fun waitScenario(exitAt: Int, read: Boolean = false) {
        allow(2, 3)
        waitForBuild(read)
        beforeStart = { collaboration.confirm(collaboration.prepare(b.id, mapOf("C" to c.id), "unrelated", 2)) }
        if (exitAt == 1) onLaunch = { it.exited(exited) }
        if (exitAt == 2) beforeResponse = { if (it == b.id && requests.getValue(it).size == 3) receipt.exited(exited) }
        send()
        drain()
        if (exitAt == 3) {
            assertTrue(a.chat.reports.isEmpty())
            assertNull(b.getJob())
            assertNull(a.getJob())
            assertEquals(3, requests.getValue(b.id).size)
            assertEquals(2, requests.getValue(a.id).size)
            receipt.exited(exited)
        }
        receipt.exited(exited)
        drain()
        assertEquals(4, requests.getValue(b.id).size)
        val input = requests.getValue(b.id).last()
        if (!read) assertTrue("CI-EXIT-1" in input && "abc123 run 48" in input)
        assertEquals(if (read) 0 else 1, b.chat.messageNodes.count { it.selectedCandidate?.inputOrigin == InputOrigin.Runtime })
        assertTrue(menus.getValue(b.id).none { ASSIGN_SESSION in it })
        val report = a.chat.reports.single()
        assertTrue((report.parts.single() as UIMessagePart.Text).text.endsWith("checked run 48: failed"))
        assertEquals(3, requests.getValue(a.id).size)
        assertTrue(requests.getValue(a.id).none { "worker progress" in it || "CI-EXIT-1" in it })
        assertEquals(report, db.reopen(a.id).reports.single())
    }

    @Test fun `exit before registration is held and delivered once`() = fixture { waitScenario(1) }
    @Test fun `exit before progress reply settles is not an ordinary notice`() = fixture { waitScenario(2) }
    @Test fun `exit after releasing both slots resumes worker then director`() = fixture { waitScenario(3) }
    @Test fun `reading the completed task consumes it instead of an extra runtime turn`() = fixture { waitScenario(1, true) }

    @Test fun `lost task converts progress to a bounded unverified report`() = fixture {
        allow()
        waitForBuild()
        send(); drain()
        receipt.lost()
        receipt.exited(exited)
        drain()
        assertEquals(3, requests.getValue(b.id).size)
        val input = a.chat.reports.single()
        assertEquals(AssistantStopReason.ERROR, (input.origin as InputOrigin.Report).result?.reason)
        val report = (input.parts.single() as UIMessagePart.Text).text
        assertTrue("unavailable" in report && "build-1" in report && "abc123" in report)
        assertTrue("worker progress" !in report)
    }

    @Test fun `foreign task cannot create an indefinite wait and optional service cannot wake worker`() = fixture {
        allow()
        waitForBuild(task = "unrelated")
        send(); drain()
        receipt.exited(exited)
        drain()
        assertEquals(3, requests.getValue(b.id).size)
        assertTrue("unavailable" in (a.chat.reports.single().parts.single() as UIMessagePart.Text).text)
    }

    @Test fun `director background result uses a runtime opening not personal authority`() = fixture {
        allow()
        shell = true
        script = { id, step -> if (id == a.id && step == 1) listOf("workspace_shell" to "{}") else null }
        send(); drain()
        receipt.exited(exited); receipt.exited(exited)
        drain()
        assertEquals(3, requests.getValue(a.id).size)
        assertTrue(ASSIGN_SESSION in menus.getValue(a.id).last())
        assertTrue("CI-EXIT-1" in requests.getValue(a.id).last())
        assertEquals(InputOrigin.Runtime, a.chat.turnAccess().origin)
        assertFalse(a.chat.turnAccess().canDirect)
        assertTrue(a.chat.reports.isEmpty())
    }

    @Test fun `optional background service is not a required result and cannot restart a worker`() = fixture {
        allow()
        waitForBuild(register = false)
        send(); drain()
        assertEquals(1, a.chat.reports.size)
        receipt.exited(exited); drain()
        assertEquals(2, requests.getValue(b.id).size)
        assertEquals(3, requests.getValue(a.id).size)
        assertTrue(b.inbox.state.value.items.isEmpty())
    }

    @Test fun `worker explicitly stopped at its observed slot never sends a report`() = fixture {
        allow()
        var seen: WorkStop? = null
        val interrupted = CompletableDeferred<Boolean>()
        afterFence = { saved ->
            if (saved.id == b.id && saved.replyNode != null && seen == null) {
                val stop = checkNotNull(collaboration.stopTarget(saved.order))
                seen = stop
                assertEquals(listOf(stop), collaboration.end(saved.order))
                assertTrue(collaboration.end(saved.order).isEmpty())
                scope.launch { interrupted.complete(collaboration.stopConfirmed(stop)) }
                kotlinx.coroutines.yield()
            }
        }
        send(); drain()
        assertNotNull(seen)
        assertTrue(interrupted.await())
        assertTrue(b.inbox.state.value.paused)
        assertTrue(a.chat.reports.isEmpty())
        assertEquals(2, requests.getValue(a.id).size)
    }

    @Test fun `source deletion cannot be undone by a delayed background event`() = fixture {
        allow()
        waitForBuild()
        send(); drain()
        a.replace(Conversation.ofId(a.id), existsInDatabase = false) { old ->
            db.repo.deleteConversationRecord(checkNotNull(old))
        }
        receipt.exited(exited); drain()
        assertNull(db.repo.getConversationById(a.id))
        assertEquals(3, requests.getValue(b.id).size)
        assertEquals(2, requests.getValue(a.id).size)
    }

    @Test fun `unconfirmed model request after report is not a new delivery opportunity`() = fixture {
        allow()
        settings = settings.copy(networkSetting = settings.networkSetting.copy(enableAutoRetry = false))
        beforeResponse = { if (it == a.id && requests.getValue(it).size >= 3) throw java.io.IOException("simulated response lost") }
        send(); drain()
        assertTrue(a.inbox.state.value.paused)
        assertEquals(1, a.chat.reports.size)
        a.inbox.resume()
        collaboration.settled(b, b.chat.order.call, TurnOutcome.Completed)
        assertNull(collaboration.dispatch(a))
        drain()
        assertEquals(3, requests.getValue(a.id).size)
        val restored = db.reopen(a.id)
        assertEquals(1, restored.reports.size)
        assertEquals(AttemptFailure.Progress.OUTCOME_UNKNOWN, restored.answer.originals.filterIsInstance<AttemptFailure>().single().progress)
    }

    @Test fun `two targets finish in reverse order while director busy and last wake is atomic`() = fixture {
        allow(2, 1)
        orders = listOf("B", "C")
        val bMayStart = CompletableDeferred<Unit>()
        var arrivals = 0
        beforeStart = { if (++arrivals == 1) bMayStart.await() }
        onComplete = { id ->
            if (id == c.id) {
                a.inbox.pause()
                bMayStart.complete(Unit)
            }
        }
        send(); drain()
        assertTrue(a.chat.reports.isEmpty())
        assertTrue(a.inbox.state.value.paused)
        assertTrue(a.inbox.takeNotices().isEmpty())
        assertNull(a.inbox.takeNext())
        a.inbox.resume()
        collaboration.dispatch(a)
        collaboration.dispatch(a)
        drain()
        assertEquals(c.id, (a.chat.reports.single().origin as InputOrigin.Report).assignment.receiver)
        assertEquals(3, requests.getValue(a.id).size)
        assertTrue(collaboration.issues(a.id).getValue(b.chat.order.call).contains("limit"))
        assertTrue(collaboration.issues(a.id).size == 1)
    }

    @Test fun `two reports wait for the original slot and each consumes exactly one new opening`() = fixture {
        allow(2, 2)
        orders = listOf("B", "C")
        val release = CompletableDeferred<Unit>()
        beforeStart = { if (starts == 1) release.await() }
        onComplete = { if (it == c.id) release.complete(Unit) }
        content = { id, _ -> when (id) { b.id -> "report-B"; c.id -> "report-C"; else -> "done" } }
        send(); drain()
        assertEquals(4, requests.getValue(a.id).size)
        val reports = a.chat.reports
        assertEquals(listOf(c.id, b.id), reports.map { (it.origin as InputOrigin.Report).assignment.receiver })
        assertTrue(requests.getValue(a.id).take(2).none { "report-C" in it || "report-B" in it })
        assertTrue("report-C" in requests.getValue(a.id)[2] && "report-B" !in requests.getValue(a.id)[2])
        assertTrue("report-B" in requests.getValue(a.id)[3])
        assertEquals(reports, db.reopen(a.id).reports)
    }

    @Test fun `revoking the worker wake during its attempt fence prevents background redispatch`() = fixture {
        val grant = allow()
        waitForBuild()
        send(); drain()
        var fenced = false
        afterFence = { saved ->
            if (saved.id == b.id && saved.turnAccess().origin == InputOrigin.Runtime &&
                saved.replyNode?.selectedCandidate?.originals?.lastOrNull() is ModelAttempt) {
                fenced = true
                collaboration.revoke(a.id, grant)
            }
        }
        receipt.exited(exited); drain()
        assertTrue(fenced)
        assertEquals(3, requests.getValue(b.id).size)
        assertEquals(2, requests.getValue(a.id).size)
        assertEquals(InputOrigin.Runtime, db.reopen(b.id).turnAccess().origin)
        assertTrue(a.chat.reports.isEmpty())
    }

    @Test fun `only the same scope can process a required result and the last wake does not refill dispatch`() = fixture {
        allow(3, 1)
        send(); drain()
        assertEquals(3, requests.getValue(a.id).size)
        assertFalse(ASSIGN_SESSION in menus.getValue(a.id).last())
        assertTrue(END_COLLABORATION in menus.getValue(a.id).last())
        assertTrue(a.chat.reports.size == 1)
        assertNull(collaboration.dispatch(a))
    }

    @Test fun `deleting just one target does not lose an independent report`() = fixture {
        allow()
        orders = listOf("B", "C")
        beforeStart = { a.inbox.pause() }
        send(); drain()
        collaboration.forget(b.id)
        a.inbox.resume()
        collaboration.dispatch(a)
        drain()
        assertEquals(c.id, (a.chat.reports.single().origin as InputOrigin.Report).assignment.receiver)
        assertEquals(3, requests.getValue(a.id).size)
    }

    @Test fun `a waited task started for a different build cannot replace the original reference`() = fixture {
        allow()
        waitForBuild()
        val normal = script
        script = { id, step -> if (id == b.id && step == 3) listOf(
            WAIT_BACKGROUND to """{"task_id":"build-1","version":"different-run"}""",
        ) else normal(id, step) }
        send(); drain()
        receipt.exited(exited); drain()
        val report = (a.chat.reports.single().parts.single() as UIMessagePart.Text).text
        assertTrue("unavailable" in report && "build-1" in report)
        assertTrue("checked run" !in report)
        assertEquals(4, requests.getValue(b.id).size)
    }

    @Test fun `worker failure reports a restricted status without unrelated output or retry`() = fixture {
        allow()
        settings = settings.copy(networkSetting = settings.networkSetting.copy(enableAutoRetry = false))
        beforeResponse = { if (it == b.id) throw java.io.IOException("private upstream message") }
        send(); drain()
        assertEquals(1, requests.getValue(b.id).size)
        val report = (a.chat.reports.single().parts.single() as UIMessagePart.Text).text
        assertTrue("ERROR" in report && "private upstream message" !in report)
        assertEquals(3, requests.getValue(a.id).size)
    }

    @Test fun `worker private supplement during an approval disconnects the remaining report`() = fixture {
        allow()
        needsApproval = true
        send(); drain()
        val target = checkNotNull(b.chat.supplementTarget())
        assertNotNull(b.commitSupplement(ConversationAction.Supplement(target, text("private instruction"))))
        val approvals = b.chat.pendingToolCalls
        for (call in approvals) {
            assertTrue(engine.resolveToolApproval(b, call.approvalId, ToolApprovalState.Approved) { run(b, it) })
        }
        drain()
        assertTrue("private instruction" in requests.getValue(b.id).last())
        assertEquals(2, requests.getValue(a.id).size)
        assertTrue(a.chat.reports.isEmpty())
    }

    @Test fun `closing one order discards only that result from a paused pair`() = fixture {
        allow()
        orders = listOf("B", "C")
        beforeStart = { a.inbox.pause() }
        send(); drain()
        collaboration.end(b.chat.order)
        a.inbox.resume()
        collaboration.dispatch(a)
        drain()
        assertEquals(c.id, (a.chat.reports.single().origin as InputOrigin.Report).assignment.receiver)
        assertEquals(3, requests.getValue(a.id).size)
    }

    @Test fun `new service and reopened database retain the order but not an old pending wake`() = fixture {
        allow()
        waitForBuild()
        send(); drain()
        val order = b.chat.order
        val worker = b.id
        val sender = a.id
        val reviewer = c.id
        collaboration.clear()
        sessions.cleanup()
        db.reopen(worker)
        installRuntime()
        suspend fun reopen(id: Uuid) = sessions.acquire(id).also { session ->
            session.initialize(load = { db.repo.getConversationById(id) })
        }
        a = reopen(sender); b = reopen(worker); c = reopen(reviewer)
        assertEquals(order, b.chat.order)
        assertTrue(b.chat.answer.calls.values.any { it.declaration.name == WAIT_BACKGROUND && it.result != null })
        assertNull(collaboration.dispatch(a))
        assertNull(collaboration.dispatch(b))
        allow()
        receipt.exited(exited)
        collaboration.settled(b, order.call, TurnOutcome.Completed)
        drain()
        assertTrue(a.chat.reports.isEmpty())
        assertEquals(3, requests.getValue(worker).size)
        assertEquals(2, requests.getValue(sender).size)
    }

    @Test fun `two workers race the last wake on separate slots with no second charge for duplicates`() = fixture {
        allow(2, 1)
        orders = listOf("B", "C")
        waitForBuild()
        val scripted = script
        script = { id, step -> scripted(if (id == c.id) b.id else id, step) }
        val launches = mutableListOf<ShellReceipt>()
        onLaunch = { launches.add(it) }
        send(); drain()
        assertEquals(2, launches.size)
        assertTrue(a.chat.reports.isEmpty())
        // Keep the first receiver inside its SQL acknowledgement while the other reserves.
        val inSql = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        afterFence = { chat ->
            if (chat.turnAccess().origin == InputOrigin.Runtime && chat.replyNode == null) {
                inSql.complete(Unit)
                release.await()
            }
        }
        launches.first().exited(exited)
        inSql.await()
        launches.first().exited(exited)
        launches.last().exited(exited)
        runCurrentTasks()
        assertEquals(1, collaboration.issues(a.id).size)
        release.complete(Unit)
        drain()
        val receivers = listOf(b, c)
        assertEquals(listOf(3, 4), receivers.map { requests.getValue(it.id).size }.sorted())
        assertEquals(1, receivers.count { it.chat.turnAccess().origin == InputOrigin.Runtime })
        assertTrue(a.chat.reports.isEmpty())
        assertEquals(2, collaboration.issues(a.id).size)
        assertEquals(2, requests.getValue(a.id).size)
    }

    @Test fun `source cache eviction and title change retain one pending delivery without observers`() = fixture {
        allow()
        waitForBuild()
        send(); drain()
        val originalId = a.id
        a.update { it.copy(title = "renamed") }
        a.flush()
        sessions.release(a.id); sessions.removeIfIdle(a)
        sessions.release(b.id); sessions.removeIfIdle(b)
        assertNull(sessions.get(originalId))
        receipt.exited(exited)
        drain()
        val reloaded = checkNotNull(sessions.get(originalId))
        assertTrue(reloaded !== a)
        assertEquals("renamed", reloaded.chat.title)
        assertEquals(1, reloaded.chat.reports.size)
        assertEquals(4, requests.getValue(b.id).size)
        assertEquals(3, requests.getValue(a.id).size)
        val copy = reloaded.chat.fork(reloaded.chat.answer.id, emptySet()) { it }!!
        assertEquals(reloaded.chat.reports, copy.reports)
        assertFalse(copy.turnAccess().canDirect)
        val fork = sessions.acquire(copy.id)
        fork.initialize(load = { copy })
        val turn = factory(fork).createContext(settings.chatInputs(copy), copy,
            live = { settings.liveTurn(copy, checkNotNull(copy.config)) })
        val access = copy.turnAccess(grantAtStart = collaboration.directorGrant(fork.id))
        assertFalse(collaboration.executors(fork, access, turn).tools.any { it.name == ASSIGN_SESSION })
        assertNull(collaboration.dispatch(fork))
    }

    @Test fun `switch away and back cannot revive a pending report`() = fixture {
        allow()
        beforeStart = { a.inbox.pause() }
        send(); drain()
        val original = a.chat.messageNodes[1]
        a.update { it.editMessage(original.selectedId, text("different task")) }
        a.update { it.selectBranch(original.id, original.selectIndex) }
        assertEquals(original.selectedId, a.chat.messageNodes[1].selectedId)
        a.inbox.resume()
        assertNull(collaboration.dispatch(a))
        drain()
        assertEquals(2, requests.getValue(a.id).size)
        assertTrue(a.chat.reports.isEmpty())
    }

    @Test fun `excluded final response cannot be copied from an earlier snapshot after reinclude`() = fixture {
        allow()
        beforeStart = { a.inbox.pause() }
        send(); drain()
        val final = b.chat.answer.originals.filterIsInstance<ModelResponse>().last().id
        val state = b.chat.contextState
        b.update { it.copy(contextState = state.copy(excludedMessages = setOf(final))) }
        b.update { it.copy(contextState = state) }
        a.inbox.resume()
        assertNull(collaboration.dispatch(a))
        assertEquals(2, requests.getValue(a.id).size)
    }

    @Test fun `queued personal topic has priority and prevents a pending report taking over`() = fixture {
        allow()
        beforeStart = { a.enqueuePersonal(QueuedInput(Uuid.random(), text("other topic"), true)) }
        send(); drain()
        assertTrue(a.chat.reports.isEmpty())
        val message = (a.inbox.takeNext() as InboxTurn.Message).message
        a.submittingMessage = message
        a.commitQueuedMessage(message)
        assertNull(collaboration.dispatch(a))
        assertEquals(InputOrigin.User, a.chat.turnAccess().origin)
        assertTrue(a.chat.reports.isEmpty())
        assertEquals(2, requests.getValue(a.id).size)
    }

    @Test fun `late stop for the previous assignment cannot stop the next one`() = fixture {
        allow(2, 3)
        var first: WorkStop? = null
        beforeResponse = { if (it == b.id && first == null) first = collaboration.stopTarget(b.chat.order) }
        script = { id, step -> if (id == a.id && step == 3) listOf(
            ASSIGN_SESSION to """{"target":"B","task":"another","deliverable":"checked"}""",
        ) else null }
        var checked = false
        afterFence = { saved ->
            if (saved.id == b.id && saved.messageNodes.size == 4 && !checked) {
                checked = true
                assertFalse(collaboration.stopConfirmed(checkNotNull(first)))
                assertTrue(b.getJob()?.isActive == true && !b.inbox.state.value.paused)
            }
        }
        send(); drain()
        assertTrue(checked)
        assertEquals(2, requests.getValue(b.id).size)
        assertEquals(2, a.chat.reports.size)
    }

    @Test fun `revocation followed by renewed grant does not authorize a late exit`() = fixture {
        val old = allow()
        waitForBuild()
        send(); drain()
        collaboration.revoke(a.id, old)
        allow()
        receipt.exited(exited)
        drain()
        assertEquals(3, requests.getValue(b.id).size)
        assertEquals(2, requests.getValue(a.id).size)
        assertTrue(b.inbox.state.value.items.isEmpty())
    }

    @Test fun `worker personal opening takes over before a background exit`() = fixture {
        allow()
        waitForBuild()
        send(); drain()
        b.commitQueuedMessage(QueuedMessage(parts = text("private change")))
        receipt.exited(exited)
        drain()
        assertEquals(3, requests.getValue(b.id).size)
        assertEquals(2, requests.getValue(a.id).size)
        assertTrue(a.chat.reports.isEmpty())
    }

    @Test fun `stop while waiting never resumes the worker or the sender`() = fixture {
        allow()
        waitForBuild()
        send(); drain()
        b.stop()
        receipt.exited(exited)
        b.inbox.resume()
        assertNull(collaboration.dispatch(b))
        drain()
        assertEquals(3, requests.getValue(b.id).size)
        assertEquals(2, requests.getValue(a.id).size)
    }

    @Test fun `change of director endpoint before delivery cannot redirect result`() = fixture {
        allow()
        beforeStart = { a.inbox.pause() }
        send(); drain()
        a.update { it.choose(settings, ConversationAction.Configure(other.id)) }
        a.inbox.resume()
        collaboration.dispatch(a)
        drain()
        assertTrue(a.chat.reports.isEmpty())
        assertEquals(2, requests.getValue(a.id).size)
        assertTrue(collaboration.issues(a.id).isNotEmpty())
    }

    // Independent review of 75101125: go through the production adapters, slot and SQL
    // barriers. The only shell substitute is the manager's per-command receipt.
    @Test fun `approved image destination cannot move to another OCR endpoint after acceptance`() = fixture {
        val chat = provider.copy(models = listOf(model, other))
        val reader = ProviderSetting.OpenAI(apiKey = "test-ocr", baseUrl = "https://first.invalid/v1", models = listOf(ocr))
        settings = settings.copy(providers = listOf(chat, reader))
        beforeStart = {
            // Same model, provider id and chat route; only the OCR endpoint changed.
            settings = settings.copy(providers = listOf(chat, reader.copy(baseUrl = "https://second.invalid/v1")))
        }
        withImage(revoke = false, rerouted = true)
        assertEquals(emptyList<String>(), imageHosts)
    }

    @Test fun `OCR endpoint change invalidates proposal before confirmation`() = fixture {
        val chat = provider.copy(models = listOf(model, other))
        val reader = ProviderSetting.OpenAI(apiKey = "test-ocr", baseUrl = "https://first.invalid/v1", models = listOf(ocr))
        settings = settings.copy(providers = listOf(chat, reader))
        val proposed = collaboration.prepare(a.id, mapOf("B" to b.id), "image review", 1)
        settings = settings.copy(providers = listOf(chat, reader.copy(baseUrl = "https://second.invalid/v1")))
        assertTrue(runCatching { collaboration.confirm(proposed) }.isFailure)
        assertTrue(requests.isEmpty())
    }

    private suspend fun regenerateWorker(end: Boolean) {
        allow()
        send(); drain()
        val order = b.chat.order
        val previous = b.chat.answer.id
        if (end) collaboration.end(order)
        val atDispatch = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        afterFence = { saved ->
            if (saved.id == b.id && saved.answer.originals.lastOrNull() is ModelAttempt) {
                atDispatch.complete(Unit)
                release.await()
            }
        }
        assertTrue(ConversationTurnCoordinator.startRegenerate(
            session = b, messageId = previous, expectedScope = checkNotNull(b.chat.regenerateScope(previous)),
            launchJob = { block -> scope.launch(start = CoroutineStart.LAZY) { block() } },
            runTurn = { session, node, confirmed -> run(session, confirmed = confirmed, regenerate = checkNotNull(node)) },
        ))
        val successor = checkNotNull(b.getJob())
        atDispatch.await()
        val token = collaboration.stopTarget(order)
        // SQL publication is non-cancellable. Submit the stop, allow commit to return,
        // then join it; never wait on stopConfirmed from inside the held barrier.
        val stop = scope.async(start = CoroutineStart.UNDISPATCHED) { token?.let { collaboration.stopConfirmed(it) } ?: false }
        release.complete(Unit)
        val stopped = stop.await()
        successor.join(); drain()
        assertFalse("old order stopped manual regeneration: $stopped, paused=${b.inbox.state.value.paused}", stopped)
        assertNull(token)
        assertFalse(b.inbox.state.value.paused)
        assertTrue(previous != b.chat.answer.id)
        assertEquals(2, requests.getValue(b.id).size)
        assertEquals(1, a.chat.reports.size)
    }

    @Test fun `ended assignment cannot acquire a stop token from manual regeneration`() = fixture {
        regenerateWorker(end = true)
    }

    @Test fun `delivered assignment cannot acquire a stop token from manual regeneration`() = fixture {
        regenerateWorker(end = false)
    }

    private suspend fun readFromReport(exitBeforeRead: Boolean) {
        allow(3, 2)
        shell = true
        script = { id, step -> when {
            id != a.id -> null
            step == 1 -> listOf("workspace_shell" to "{}", ASSIGN_SESSION to
                """{"target":"B","task":"check","deliverable":"findings"}""")
            step == 3 -> listOf("workspace_shell_output" to "{}", "workspace_shell" to """{"second":true}""")
            else -> null
        } }
        beforeRead = { if (exitBeforeRead) receipt.exited(exited) }
        send(); drain()
        // Exit callback may run after readOutput already observed a finished command.
        receipt.exited(exited); drain()
        val sent = requests.getValue(a.id)
        assertEquals("HTTP after cross-reply consumption, origins=${a.chat.messageNodes.map { it.selectedCandidate?.inputOrigin?.javaClass?.simpleName }}", 4, sent.size)
        assertTrue("build-1 failed" in sent.last())
        assertTrue(sent.none { "CI-EXIT-1" in it })
        assertEquals(1, a.chat.reports.size)
        // The second wake is still usable, not silently charged for the consumed task.
        val another = checkNotNull(secondReceipt)
        another.exited(exited.copy(text = "distinct exit")); drain()
        assertEquals(5, sent.size)
        assertTrue("distinct exit" in sent.last())
        assertTrue(collaboration.issues(a.id).isEmpty())
    }

    @Test fun `different director reply consumes an already queued task before it can wake`() = fixture {
        readFromReport(exitBeforeRead = true)
    }

    @Test fun `different director reply consumes a task before exit callback publication`() = fixture {
        readFromReport(exitBeforeRead = false)
    }

    private suspend fun closeDuringDelivery(attempt: Boolean) {
        allow(3, 3)
        orders = listOf("B", "C")
        beforeStart = { a.inbox.pause() }
        send(); drain()
        assertTrue(a.chat.reports.isEmpty())
        val both = setOf(b.chat.order, c.chat.order)
        var closed: InputOrigin.Assignment? = null
        afterFence = { saved ->
            if (saved.id == a.id && saved.reports.size == 1 && closed == null &&
                (if (attempt) saved.replyNode?.selectedCandidate?.originals?.lastOrNull() is ModelAttempt
                 else saved.messageNodes.last().selectedId == saved.reports.single().id)) {
                closed = (saved.reports.single().origin as InputOrigin.Report).assignment
                collaboration.end(checkNotNull(closed))
            }
        }
        a.inbox.resume()
        checkNotNull(collaboration.dispatch(a)).join(); drain()
        val ended = checkNotNull(closed)
        val delivered = a.chat.reports.map { (it.origin as InputOrigin.Report).assignment }
        assertEquals("director paused=${a.inbox.state.value.paused}, reports=${delivered.size}, issues=${collaboration.issues(a.id).values}",
            3, requests.getValue(a.id).size)
        assertFalse(a.inbox.state.value.paused)
        assertEquals(listOf(ended, (both - ended).single()), delivered)
        assertTrue(ASSIGN_SESSION in menus.getValue(a.id).last())
        assertEquals(2, db.reopen(a.id).reports.size)
    }

    @Test fun `closing one committed report before its first attempt leaves sibling delivery intact`() = fixture {
        closeDuringDelivery(attempt = true)
    }

    @Test fun `closing one report during successful input commit leaves sibling delivery intact`() = fixture {
        closeDuringDelivery(attempt = false)
    }

    @Test fun `explicit content filter is not a completed worker answer even with visible text`() = fixture {
        allow()
        finishReason = { if (it == b.id) "content_filter" else "stop" }
        content = { id, _ -> if (id == b.id) "filtered-sensitive" else "ok" }
        send(); drain()
        val report = a.chat.reports.single()
        val returned = (report.origin as InputOrigin.Report).result!!
        assertEquals("${report.parts}", AssistantStopReason.ERROR, returned.reason)
        assertTrue(requests.getValue(a.id).none { "filtered-sensitive" in it })
        assertEquals(1, requests.getValue(b.id).size)
        assertEquals(report, db.reopen(a.id).reports.single())
    }

    @Test fun `approval continuation binds its new worker slot but not the old stop receipt`() = fixture {
        allow()
        needsApproval = true
        var original: WorkStop? = null
        var resumed: WorkStop? = null
        beforeResponse = { id -> if (id == b.id) {
            val current = collaboration.stopTarget(b.chat.order)
            if (requests.getValue(id).size == 1) original = current else resumed = current
        } }
        send(); drain()
        val firstSlot = checkNotNull(original)
        assertNull(collaboration.stopTarget(b.chat.order))
        val (first, second) = b.chat.pendingToolCalls
        assertTrue(engine.resolveToolApproval(b, first.approvalId, ToolApprovalState.Approved) { error("too early") })
        val resume = scope.async(start = CoroutineStart.LAZY) {
            engine.resolveToolApproval(b, second.approvalId, ToolApprovalState.Approved) { run(b, it) }
        }
        afterFence = { saved ->
            if (saved.id == b.id && saved.replyNode?.selectedCandidate?.originals?.lastOrNull() is ModelAttempt) {
                assertFalse(collaboration.stopConfirmed(firstSlot))
                assertFalse(b.inbox.state.value.paused)
            }
        }
        b.setJob(resume)
        assertTrue(resume.await()); drain()
        assertTrue(firstSlot.execution != checkNotNull(resumed).execution)
        assertEquals(2, effects)
        assertEquals(2, requests.getValue(b.id).size)
        assertEquals(1, a.chat.reports.size)
        assertNull(collaboration.stopTarget(b.chat.order))
    }

    @Test fun `reading one task from a queued batch preserves the unconsumed sibling`() = fixture {
        allow(2, 2)
        shell = true
        script = { id, step -> when {
            id != a.id -> null
            step == 1 -> listOf(ASSIGN_SESSION to """{"target":"B","task":"review","deliverable":"result"}""",
                "workspace_shell" to "{}", "workspace_shell" to """{"second":true}""")
            step == 3 -> listOf("workspace_shell_output" to "{}")
            else -> null
        } }
        // A waits in the same slot until B's report is ready. Both exits are known before
        // A settles, so the director's two notices form one batch behind that report.
        val blockWorker = CompletableDeferred<Unit>()
        beforeStart = { blockWorker.await() }
        onLaunch = { it.exited(if (it === secondReceipt) exited.copy(text = "independent result") else exited) }
        var held = false
        afterFence = { chat ->
            if (!held && chat.id == a.id && chat.replyNode?.selectedCandidate?.originals?.lastOrNull() is ModelResponse &&
                requests[a.id]?.size == 2) {
                held = true
                blockWorker.complete(Unit)
                checkNotNull(b.getJob()).join()
            }
        }
        send(); drain()
        assertTrue(held)
        val sent = requests.getValue(a.id)
        assertEquals(5, sent.size)
        assertTrue("independent result" in sent.last())
        assertTrue(sent.none { "CI-EXIT-1" in it })
        assertTrue(collaboration.issues(a.id).isEmpty())
        assertEquals(1, a.chat.reports.size)
    }

    @Test fun `rejected director cannot be woken by accepted work or a late exit`() = fixture {
        allow(2, 3)
        shell = true
        script = { id, step -> if (id == a.id && step == 1) listOf(
            ASSIGN_SESSION to """{"target":"B","task":"review","deliverable":"result"}""",
            "workspace_shell" to "{}") else null }
        finishReason = { if (it == a.id) "content_filter" else "stop" }
        send(); drain()
        receipt.exited(exited); drain()
        assertEquals(1, requests.getValue(b.id).size)
        assertEquals(2, requests.getValue(a.id).size)
        assertTrue(a.chat.reports.isEmpty())
        assertFalse(a.chat.accepted(b.chat.order))
        assertTrue(db.reopen(a.id).answer.originals.filterIsInstance<ModelResponse>().last().outputRejected)
    }

    @Test fun `worker rejection after a required background wait is terminal evidence not a wait`() = fixture {
        allow(2, 2)
        waitForBuild()
        finishReason = { if (it == b.id) "incomplete:content_filter" else "stop" }
        send(); drain()
        assertEquals(1, a.chat.reports.size)
        receipt.exited(exited); drain()
        assertEquals(3, requests.getValue(a.id).size)
        assertEquals(3, requests.getValue(b.id).size)
        val report = (a.chat.reports.single().origin as InputOrigin.Report).result!!
        assertEquals(AssistantStopReason.ERROR, report.reason)
        assertTrue(requests.getValue(a.id).none { "worker progress" in it || "CI-EXIT-1" in it })
        assertTrue(db.reopen(b.id).includes(report))
    }

    private suspend fun ordinaryNotice() {
        b.inbox.post("ordinary", UIMessagePart.Notice("other", "ordinary-notice"))
        assertEquals(InboxTurn.Notices, b.inbox.takeNext())
        val turn = scope.async(start = CoroutineStart.LAZY) {
            b.update { it.appendNotices(b.inbox.takeNotices()) }
            b.flush()
            run(b)
        }
        b.setJob(turn)
        assertEquals(TurnOutcome.Completed, turn.await())
        drain()
    }

    private suspend fun withManagedBuild(readFirst: Boolean, block: suspend (ControlledShell) -> Unit) {
        val process = ControlledShell(readFirst)
        managed = process
        script = { id, step -> when {
            id != b.id -> null
            step == 1 -> listOf("workspace_shell" to "{}")
            step == 2 -> listOf(WAIT_BACKGROUND to """{"task_id":"${process.id}","version":"commit-abc run 78"}""")
            else -> emptyList()
        } }
        content = { id, step -> when {
            id != b.id -> "director"
            step == 3 -> "old-progress-only"
            step == 5 -> "unrelated-private-answer"
            else -> "fixed by new order"
        } }
        try { block(process) } finally { process.close() }
    }

    private suspend fun foreignRead(readFirst: Boolean) = withManagedBuild(readFirst) { process ->
        allow(2, 2) // one unresolved report and one new assignment's report, no spare wake
        val initial = script
        script = { id, step -> when {
            id == b.id && step == 4 -> listOf("workspace_shell_output" to """{"task_id":"${process.id}"}""")
            id == a.id && step == 3 -> listOf(ASSIGN_SESSION to
                """{"target":"B","task":"repair","deliverable":"new evidence"}""")
            else -> initial(id, step)
        } }
        send(); drain()
        assertTrue(a.chat.reports.isEmpty())
        assertEquals(3, requests.getValue(b.id).size)
        val first = b.chat.order
        a.inbox.pause()
        ordinaryNotice()
        val sent = requests.getValue(b.id)
        assertEquals(5, sent.size)
        assertTrue("ordinary-notice" in sent[3] && "private-build-log" in sent[4])
        assertEquals(1, b.chat.messageNodes.count { it.selectedCandidate?.inputOrigin == InputOrigin.Runtime })
        assertTrue(a.chat.reports.isEmpty())
        a.inbox.resume()
        collaboration.dispatch(a)?.join(); drain()
        val reports = a.chat.reports
        val evidence = reports.firstOrNull()
        val returned = evidence?.origin as? InputOrigin.Report
        val summary = "reports=${reports.size}, first=${returned?.result?.reason}, body=${evidence?.parts}, starts=$starts"
        assertEquals(summary, 2, reports.size)
        assertEquals(summary, 2, starts)
        assertEquals(first, returned!!.assignment)
        assertEquals(summary, AssistantStopReason.ERROR, returned.result?.reason)
        assertNull(returned.result?.response)
        val text = (evidence!!.parts.single() as UIMessagePart.Text).text
        assertTrue(summary, "verify manually" in text && process.id in text && "commit-abc run 78" in text)
        assertTrue(requests.getValue(a.id).none {
            "old-progress-only" in it || "unrelated-private-answer" in it || "ordinary-notice" in it || "private-build-log" in it
        })
        assertTrue((reports.last().parts.single() as UIMessagePart.Text).text.endsWith("fixed by new order"))
        assertEquals(5, requests.getValue(a.id).size)
        assertEquals(6, sent.size)
        assertTrue(collaboration.issues(a.id).isEmpty())
        assertEquals(reports, db.reopen(a.id).reports)
    }

    @Test fun `ordinary notice reads required task after publication without stranding worker`() = fixture {
        foreignRead(readFirst = false)
    }

    @Test fun `ordinary notice reads required task before publication without completing progress`() = fixture {
        foreignRead(readFirst = true)
    }

    @Test fun `managed task read by its own reply can finish without a separate worker wake`() = fixture {
        allow(1, 1)
        withManagedBuild(readFirst = true) { process ->
            val initial = script
            script = { id, step -> if (id == b.id && step == 3)
                listOf("workspace_shell_output" to """{"task_id":"${process.id}"}""") else initial(id, step) }
            content = { _, _ -> "verified via own read" }
            send(); drain()
            assertEquals(4, requests.getValue(b.id).size)
            assertTrue("private-build-log" in requests.getValue(b.id).last())
            assertEquals(3, requests.getValue(a.id).size)
            assertTrue((a.chat.reports.single().parts.single() as UIMessagePart.Text).text.endsWith("verified via own read"))
        }
    }

    @Test fun `ordinary notice without a read does not take over the managed continuation`() = fixture {
        allow(1, 2)
        withManagedBuild(readFirst = false) { process ->
            send(); drain()
            ordinaryNotice()
            assertTrue(a.chat.reports.isEmpty())
            content = { _, _ -> "verified on authorized continuation" }
            process.finish(); drain()
            assertEquals(5, requests.getValue(b.id).size)
            assertTrue("commit-abc run 78" in requests.getValue(b.id).last())
            assertTrue((a.chat.reports.single().parts.single() as UIMessagePart.Text).text.endsWith("verified on authorized continuation"))
            assertEquals(3, requests.getValue(a.id).size)
        }
    }

    @Test fun `ending a wait after the unrelated read cancels the pending verification only`() = fixture {
        allow(2, 2)
        withManagedBuild(readFirst = false) { process ->
            val start = script
            script = { id, step -> if (id == b.id && step == 4) listOf(
                "workspace_shell_output" to """{"task_id":"${process.id}"}""",
            ) else start(id, step) }
            send(); drain()
            a.inbox.pause()
            ordinaryNotice()
            collaboration.end(b.chat.order)
            a.inbox.resume()
            assertNull(collaboration.dispatch(a))
            drain()
            assertEquals(2, requests.getValue(a.id).size)
            assertEquals(5, requests.getValue(b.id).size)
            assertTrue(a.chat.reports.isEmpty())
        }
    }

    @Test fun `withdrawn worker batch reports all unprocessed references once without consuming worker quota`() = fixture {
        allow(1, 1)
        shell = true
        script = { id, step -> when {
            id != b.id -> null
            step == 1 -> listOf("workspace_shell" to "{}", "workspace_shell" to """{"second":true}""")
            step == 2 -> listOf(
                WAIT_BACKGROUND to """{"task_id":"build-1","version":"CI 78"}""",
                WAIT_BACKGROUND to """{"task_id":"build-2","version":"CI 79"}""",
            )
            step == 4 -> listOf("workspace_shell_output" to "{}", "workspace_shell_output" to "{}")
            else -> emptyList()
        } }
        beforeRead = {
            receipt.exited(exited)
            checkNotNull(secondReceipt).exited(exited.copy(text = "other result"))
        }
        send(); drain()
        assertTrue(a.chat.reports.isEmpty())
        ordinaryNotice()
        checkNotNull(secondReceipt).lost()
        receipt.exited(exited)
        drain()
        assertEquals(5, requests.getValue(b.id).size)
        assertEquals(3, requests.getValue(a.id).size)
        val returned = a.chat.reports.single()
        val message = (returned.parts.single() as UIMessagePart.Text).text
        assertTrue(message, "verify manually" in message && "build-1 (CI 78)" in message && "build-2 (CI 79)" in message)
        assertEquals(AssistantStopReason.ERROR, (returned.origin as InputOrigin.Report).result!!.reason)
        assertTrue(collaboration.issues(a.id).isEmpty())
    }
    private suspend fun approveWrite() {
        val pending = b.chat.pendingToolCalls.single()
        val resume = scope.async(start = CoroutineStart.LAZY) {
            engine.resolveToolApproval(b, pending.approvalId, ToolApprovalState.Approved) { run(b, it) }
        }
        b.setJob(resume)
        assertTrue(resume.await())
        drain()
    }

    @Test fun `D05 director inspects work then independent review and repair before closing without observers`() = fixture {
        val file = File.createTempFile("review", ".txt")
        try {
            projectFile = file
            debugEnabled = false
            val controls: CollaborationControls = collaboration
            val proposal = controls.prepare(a.id, mapOf("B" to b.id, "C" to c.id), "fix v1; stop at verified v2", 3, 3)
            assertTrue(proposal.source.tools)
            assertTrue(proposal.source.model.contains(model.modelId))
            assertNull(controls.observe(a.id).first().grant)
            val grant = controls.confirm(proposal)
            repeat(2) { assertEquals(grant, controls.observe(a.id).first().grant?.id) }
            assertTrue(requests.isEmpty())
            script = { id, step -> when {
                id == a.id && step == 1 -> listOf(ASSIGN_SESSION to
                    """{"target":"B","task":"implement","deliverable":"commit and evidence"}""")
                id == a.id && (step == 3 || step == 8) -> listOf("inspect" to "{}")
                id == a.id && step == 4 -> listOf(ASSIGN_SESSION to
                    """{"target":"C","task":"review artifact-v1 independently","deliverable":"blocking findings"}""")
                id == a.id && step == 6 -> listOf(ASSIGN_SESSION to
                    """{"target":"B","task":"fix blocker-42","deliverable":"recheck v2"}""")
                id == a.id && step == 9 -> listOf(END_COLLABORATION to """{"conclusion":"v2 verified"}""")
                id == b.id && (step == 1 || step == 3) -> listOf("write" to "{}")
                id == c.id && step == 1 -> listOf("inspect" to "{}")
                else -> emptyList()
            } }
            content = { id, step -> when (id) {
                b.id -> if (step == 2) "implementation-ready" else "fix-ready"
                c.id -> "blocker-42"
                else -> if (step == 10) "verified and closed" else "yielding"
            } }
            send(); drain()
            assertEquals(0, effects)
            assertNull(a.getJob())
            repeat(2) {
                val director = controls.observe(a.id).first()
                val worker = controls.observe(b.id).first()
                assertEquals(WorkPhase.APPROVAL, director.work.single().phase)
                assertEquals(director.work, worker.work)
                assertNull(worker.grant)
                assertTrue(controls.observe(c.id).first().work.isEmpty())
            }
            assertEquals(2, requests.getValue(a.id).size)
            assertNull(requests[c.id])
            approveWrite()
            assertEquals(listOf(a.id to "artifact-v1", c.id to "artifact-v1"), inspected)
            assertEquals(1, effects)
            assertEquals(2, a.chat.reports.size)
            assertEquals(3, controls.observe(a.id).first().grant?.dispatched)
            assertEquals(2, controls.observe(a.id).first().grant?.woken)
            assertTrue("private context" !in requests.getValue(c.id).first())
            assertTrue("artifact-v1" in requests.getValue(c.id).last())
            assertTrue("fix blocker-42" in requests.getValue(b.id)[2])
            approveWrite()
            assertEquals(2, effects)
            assertEquals(a.id to "artifact-v2", inspected.last())
            val sent = requests.getValue(a.id)
            assertEquals(10, sent.size)
            assertTrue("implementation-ready" in sent[2] && "artifact-v1" in sent[3])
            assertTrue("blocker-42" in sent[5] && "fix-ready" in sent[7] && "artifact-v2" in sent[8])
            assertFalse(ASSIGN_SESSION in menus.getValue(a.id)[7])
            assertTrue(listOf(b, c).all { session -> menus.getValue(session.id).none { ASSIGN_SESSION in it } })
            assertFalse(controls.observe(a.id).first().active)
            assertEquals(listOf("inspect", END_COLLABORATION), a.chat.answer.calls.values.map { it.declaration.name })
            assertTrue(a.chat.answer.calls.values.all { it.result?.outcome == LocalResult.Outcome.SUCCESS })
            val saved = db.reopen(a.id).collaborationHistory()
            assertEquals(listOf(b.id, c.id, b.id), saved.reports.map { it.assignment.receiver })
            assertEquals(3, saved.outgoing.size)
            assertTrue(saved.unresolved.isEmpty())
            val orders = db.repo.assignmentReceipts(saved.outgoing.mapTo(mutableSetOf()) { it.call })
            assertEquals(3, orders.size)
            assertTrue(saved.outgoing.all { site -> orders.count(site::matches) == 1 })
            val workerHistory = db.reopen(b.id).collaborationHistory()
            val query = workerHistory.query(controls.observe(b.id).first())
            assertEquals(2, query.incoming.size)
            val metadata = db.repo.reportReceipts(query.incoming)
            assertEquals(query.incoming, metadata.map { it.assignment }.toSet())
            val received = query.resolve(emptyList(), metadata)
            assertTrue(received.all { it.phase == WorkPhase.REPORTED && !it.canEnd })
            val ended = CollaborationSnapshot(work = query.incoming.map { WorkView(it, WorkPhase.ENDED) })
            assertEquals(received, workerHistory.records(ended, received))
            assertTrue(db.repo.reportReceipts(query.incoming.map { it.copy(grantId = Uuid.random()) }.toSet()).isEmpty())
            assertEquals(1, db.reopen(c.id).collaborationHistory().received.size)
            assertEquals(4, requests.getValue(b.id).size)
            assertEquals(2, requests.getValue(c.id).size)
        } finally { file.delete() }
    }

    @Test fun `D05 only original receiver matches an outstanding receipt across fork and restart`() = fixture {
        allow()
        needsApproval = true
        send(); drain()
        val order = b.chat.order
        val fork = checkNotNull(b.chat.fork(order.call, emptySet()) { it })
        db.repo.insertFork(b.id, fork)
        assertTrue(fork.collaborationHistory().received.isEmpty())
        val saved = db.reopen(a.id)
        installRuntime()
        repeat(2) {
            assertFalse(collaboration.observe(a.id).first().active)
            val site = saved.collaborationHistory().unresolved.single()
            assertTrue(site.matches(order))
            assertFalse(site.copy(execution = Uuid.random()).matches(order))
            val matches = db.repo.assignmentReceipts(setOf(site.call))
            assertEquals(listOf(order), matches)
            val query = saved.collaborationHistory().query(collaboration.observe(a.id).first())
            assertEquals(WorkView(order, WorkPhase.VERIFY), query.resolve(matches, emptyList()).single())
            assertTrue(db.repo.reportReceipts(setOf(order)).isEmpty())
            assertTrue(collaboration.end(order).isEmpty())
        }
        assertEquals(2, requests.getValue(a.id).size)
        assertEquals(1, requests.getValue(b.id).size)
        assertEquals(0, effects)
    }

    @Test fun `D05 revoke returns a one execution stop but declining to stop lets the worker finish`() = fixture {
        val grant = allow()
        var stop: WorkStop? = null
        beforeResponse = { id -> if (id == b.id) {
            stop = collaboration.revoke(a.id, grant).single()
            assertTrue(collaboration.revoke(a.id, grant).isEmpty())
        } }
        send(); drain()
        assertFalse(collaboration.stopConfirmed(checkNotNull(stop)))
        assertTrue(b.chat.answer.originals.any { it is ModelResponse })
        assertFalse(b.inbox.state.value.paused)
        assertFalse(collaboration.observe(a.id).first().active)
        assertTrue(db.reopen(a.id).reports.isEmpty())
    }

    @Test fun `D05 failed CI and read of the same exit produce one report without an unauthorized repair`() = fixture {
        withManagedBuild(readFirst = false) { process ->
            collaboration.confirm(collaboration.prepare(a.id, mapOf("B" to b.id), "verify commit-abc only; no repair", 1, 2))
            val initial = script
            script = { id, step -> when {
                id == b.id && step == 4 -> listOf("workspace_shell_output" to """{"task_id":"${process.id}"}""")
                id == a.id && step == 3 -> listOf(END_COLLABORATION to """{"conclusion":"run 78 failed; stop"}""")
                else -> initial(id, step)
            } }
            content = { id, step -> when {
                id != b.id -> "yield"
                step == 3 -> "CI pending on commit-abc"
                else -> "run 78 for commit-abc failed with exit 7"
            } }
            send(); drain()
            assertEquals(WorkPhase.WAITING, collaboration.observe(a.id).first().work.single().phase)
            assertEquals(2, requests.getValue(a.id).size)
            assertTrue(a.chat.reports.isEmpty())
            assertNull(b.getJob())
            process.finish(); drain()
            val worker = requests.getValue(b.id)
            assertEquals(5, worker.size)
            assertTrue("commit-abc run 78" in worker[3] && "private-build-log" in worker[4])
            val sent = requests.getValue(a.id)
            assertEquals(4, sent.size)
            assertTrue("run 78 for commit-abc failed" in sent[2])
            assertTrue(sent.none { "CI pending" in it || "private-build-log" in it })
            assertFalse(ASSIGN_SESSION in menus.getValue(a.id)[2])
            assertEquals(1, starts)
            assertEquals(1, db.reopen(a.id).reports.size)
            assertEquals(1, db.reopen(b.id).messageNodes.count { it.selectedCandidate?.inputOrigin == InputOrigin.Runtime })
        }
    }

    @Test fun `D05 identical order report and personal text across handoff fork and model switch only bind personal decisions`() = fixture {
        stateTools = true
        val decision = "Keep all raw files"
        fun decide(source: String) = listOf(SESSION_STATE to
            """{"action":"decide","confirmed":"$decision","scope":"this project","source":"$source"}""")
        fun Conversation.ref(id: Uuid) = ContextHistory(this).byId.getValue(id).bodyRef()
        allow()
        script = { id, step -> when {
            id == a.id && step == 1 -> listOf(ASSIGN_SESSION to
                """{"target":"B","task":"$decision","deliverable":"advise"}""")
            id == b.id && step == 1 || id == a.id && step == 3 -> decide("last_user")
            id == b.id && step == 2 -> decide(b.chat.ref(b.chat.order.call))
            id == a.id && step == 4 -> decide(a.chat.ref(a.chat.reports.single().id))
            else -> emptyList()
        } }
        content = { _, _ -> "$decision. " + "evidence ".repeat(450) }
        send(); drain()
        for ((session, input) in listOf(b to b.chat.order.call, a to a.chat.reports.single().id)) {
            val chat = session.chat
            val calls = chat.answer.calls.values.filter { it.declaration.name == SESSION_STATE }
            assertEquals(2, calls.size)
            assertTrue(calls.all { it.result?.outcome == LocalResult.Outcome.FAILED })
            assertTrue(chat.contextState.work.isEmpty())
            val original = ContextHistory(chat).byId.getValue(input)
            assertFalse(original.personalInput)
            // The positive control is literally the same material, but entered by the user.
            val personal = QueuedMessage(parts = original.parts)
            session.commitQueuedMessage(personal)
            val source = ContextHistory(session.chat)
            val compact = ContextManager(null) { _, _ -> decision }.compact(source, 1, "")
            assertTrue(compact.checkpoints.single().replaced.orEmpty().any { it.messageId == input })
            session.commitContext(source, compact.state, requireIdle = true)
            val copy = checkNotNull(session.chat.fork(personal.id, emptySet()) { it })
            db.repo.insertFork(session.id, copy)
            val fork = sessions.acquire(copy.id)
            fork.initialize(load = { db.repo.getConversationById(copy.id) })
            fork.update { it.choose(settings, ConversationAction.Configure(other.id)) }
            fork.flush()
            assertEquals(1, ContextHistory(fork.chat).checkpoints.size)
            assertFalse(collaboration.observe(copy.id).first().active)
            val accepted = fork.chat.ref(personal.id)
            script = { _, step -> when (step) {
                1 -> decide(fork.chat.ref(input))
                2 -> decide(if (session == a) "last_user" else accepted)
                else -> emptyList()
            } }
            val job = scope.async(start = CoroutineStart.LAZY) { run(fork) }
            fork.setJob(job)
            assertEquals(TurnOutcome.Completed, job.await())
            val saved = checkNotNull(db.repo.getConversationById(copy.id))
            assertEquals(other.id, saved.answer.originals.filterIsInstance<ExecutionStart>().single().source.modelId)
            assertTrue(menus.getValue(copy.id).none { ASSIGN_SESSION in it })
            assertEquals(listOf(LocalResult.Outcome.FAILED, LocalResult.Outcome.SUCCESS),
                saved.answer.calls.values.map { it.result?.outcome })
            assertEquals(accepted, ContextHistory(saved).work.decisions.values.single().source)
        }
    }

    @Test fun `D05 local preview reveals configured approvals but no secret or dispatch and stale confirmation cannot renew`() = fixture {
        val workspace = WorkspaceEntity(Uuid.random().toString(), "Project", "/private", createdAt = 1, updatedAt = 1,
            toolApprovals = """{"workspace_shell":false,"workspace_edit_file":true}""")
        val view = workspace.collaborationWorkspace()
        assertTrue("workspace_edit_file" in view.approvals)
        assertFalse("workspace_shell" in view.approvals)
        assertFalse("/private" in view.toString())
        settings = settings.copy(providers = listOf(provider.copy(baseUrl = "https://example.org/private/?key=secret")))
        val preview = collaboration.prepare(a.id, mapOf("B" to b.id), "stop here", 1)
        val endpoint = preview.targets.getValue("B")
        assertTrue("example.org" in endpoint.model)
        assertFalse("secret" in endpoint.toString() || "private" in endpoint.toString())
        val grant = allow()
        assertTrue(runCatching { collaboration.confirm(preview) }.isFailure)
        assertEquals(grant, collaboration.observe(a.id).first().grant?.id)
        assertTrue(requests.isEmpty())
    }

    @Test fun `D05 choosing without confirming never exposes orders or enqueues work`() = fixture {
        collaboration.prepare(a.id, mapOf("B" to b.id), "inspect", 1)
        script = { _, _ -> emptyList() }
        send(); drain()
        assertFalse(ASSIGN_SESSION in menus.getValue(a.id).single())
        assertEquals(1, requests.getValue(a.id).size)
        assertNull(requests[b.id])
        assertTrue(db.reopen(b.id).messageNodes.isEmpty())
        assertFalse(collaboration.observe(a.id).first().active)
    }

    @Test fun `D05 saving an empty local conversation makes it selectable without sending or granting`() = fixture {
        val blank = sessions.acquire(Uuid.random())
        blank.initialize(load = { null }, create = { settings.newConversation(blank.id, role.id, null) })
        assertTrue(runCatching { collaboration.prepare(a.id, mapOf("B" to blank.id), "review", 1) }.isFailure)
        blank.retainDraft()
        assertTrue(db.reopen(blank.id).messageNodes.isEmpty())
        val proposal = collaboration.prepare(a.id, mapOf("B" to blank.id), "review", 1)
        assertEquals(blank.id, proposal.targets.getValue("B").id)
        assertNull(collaboration.observe(a.id).first().grant)
        assertTrue(requests.isEmpty())
    }

    @Test fun `D05 first personal send after confirmation dispatches once and paused approval has no running stop`() = fixture {
        val grant = allow()
        needsApproval = true
        a.commitQueuedMessage(QueuedMessage(parts = text("start the authorized work")))
        assertEquals(grant, collaboration.observe(a.id).first().grant?.id)
        assertTrue(requests.isEmpty())
        send(); drain()
        assertEquals(1, starts)
        assertTrue("start the authorized work" in requests.getValue(a.id).first())
        assertEquals(WorkPhase.APPROVAL, collaboration.observe(b.id).first().work.single().phase)
        assertTrue(collaboration.revoke(a.id, grant).isEmpty())
        assertFalse(collaboration.observe(b.id).first().active)
        assertEquals(2, b.chat.pendingToolCalls.size)
        assertEquals(0, effects)
        assertEquals(1, requests.getValue(b.id).size)
    }
}
