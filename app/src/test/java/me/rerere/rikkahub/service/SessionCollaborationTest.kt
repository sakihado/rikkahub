package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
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
import me.rerere.rikkahub.data.ai.UsageRecorder
import me.rerere.rikkahub.data.ai.chatInputs
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.context.personalInput
import me.rerere.rikkahub.data.ai.liveTurn
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.ai.tools.local.buildDebugReadTool
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AuthoredText
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.ExecutionStart
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.PendingSupplement
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.data.model.addCandidate
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.model.replyNode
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
import java.io.File
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.uuid.Uuid

/** Production factory, step preparation, model adapters, execution slots and SQLite. Replace
 * Android services and intercept all HTTP in memory, including handoff and OCR requests. */
class SessionCollaborationTest {
    private val model = Model("worker", contextLength = 128000, abilities = listOf(ModelAbility.TOOL))
    private val other = Model("replacement", abilities = listOf(ModelAbility.TOOL))
    private val ocr = Model("reader", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
    private val provider = ProviderSetting.OpenAI(apiKey = "test", models = listOf(model, other, ocr))
    private val role = Assistant(chatModelId = model.id, streamOutput = false)
    private var settings = Settings(ocrModelId = ocr.id, assistants = listOf(role), chatModelId = model.id, providers = listOf(provider))
    private val engine = TurnEngine()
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
    private val receiverOutcomes = mutableListOf<TurnOutcome>()
    private var starts = 0
    private var workspaceKey: String? = null
    private var beforeStart: suspend () -> Unit = {}
    private var afterFence: suspend (Conversation) -> Unit = {}
    private var usage = ""
    private var orders = listOf("B")
    private var needsApproval = false
    private var debugEnabled = true
    private var effects = 0
    private fun text(value: String) = listOf(UIMessagePart.Text(value))

    private fun factory(session: ConversationSession): ChatRequestFactory {
        val client = clients.newBuilder().addInterceptor { chain ->
            val body = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            val json = JsonInstant.parseToJsonElement(body).jsonObject
            val names = json["tools"]?.jsonArray.orEmpty().map {
                it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content
            }
            val sent = requests.getOrPut(session.id) { mutableListOf() }
            sent.add(body)
            menus.getOrPut(session.id) { mutableListOf() }.add(names)
            val calls = when {
                sent.size > 1 -> emptyList()
                session === a && ASSIGN_SESSION in names -> orders.map { target ->
                    ASSIGN_SESSION to """{"target":"$target","task":"same","deliverable":"test result"}"""
                }
                needsApproval && "write" in names -> List(2) { "write" to "{}" }
                else -> emptyList()
            }
            val output = if (calls.isEmpty()) "\"content\":\"done\"" else calls.mapIndexed { index, (name, args) ->
                val arguments = JsonInstant.encodeToString(args)
                val id = if (name == ASSIGN_SESSION) "same-provider-id" else "call-$index"
                """{"id":"$id","type":"function","function":{"name":"$name","arguments":$arguments}}"""
            }.joinToString(prefix = "\"tool_calls\":[", postfix = "]")
            beforeResponse(session.id)
            val finish = if (calls.isEmpty()) "stop" else "tool_calls"
            val response = """{"id":"test",${usage}"choices":[{"index":0,"message":{"role":"assistant",$output},"finish_reason":"$finish"}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val manager = ProviderManager(client, null) { _, _ -> error("not an account") }
        return ChatRequestFactory(manager, UsageRecorder(FakeUsageRecordDAO(), scope), AppRequestMeter, object : ChatRequestHost {
            override val context get() = error("no Android document rendering")
            override val workspaces get() = error("no mounted workspace")
            override val hostReady = false
            override val media = GeneratedMediaSaver { error("no generated images") }
            override suspend fun memory(id: String) = error("no memory")
            override suspend fun options(inputs: LocalOptions, chat: Conversation, switchable: Boolean, executing: Boolean) =
                chat.options(inputs, switchable, ToolEnvironment()).also { duringDiscovery(chat.id) }
            override suspend fun tools(
                resources: LocalResources, scope: LocalTurnScope, options: ConversationOptions, conversationId: Uuid,
                live: LiveTurn, currentHandoff: suspend () -> JsonObject, currentHistory: () -> Pair<ContextHistory, Uuid?>,
            ) = listOfNotNull(
                Tool("write", "local effect", needsApproval = { true }) { effects++; text("ok") },
                if (debugEnabled) buildDebugReadTool { error("no diagnostic read") } else null,
            )
        })
    }

    private fun fixture(block: suspend () -> Unit) = runTest {
        scope = backgroundScope
        HistoryDatabase().use { database ->
            db = database
            db.create()
            val store = object : ConversationStore by db.store {
                override suspend fun write(previous: Conversation?, current: Conversation, reason: ConversationWriteReason): Conversation {
                    val saved = db.store.write(previous, current, reason)
                    afterFence(saved)
                    return saved
                }
            }
            sessions = ConversationSessionManager(scope, store, { Conversation.ofId(it) }, { _, _ -> })
            suspend fun open(): ConversationSession {
                val draft = settings.newConversation(Uuid.random(), role.id, null)
                val session = sessions.acquire(draft.id)
                session.initialize(load = { null }, create = { draft })
                session.retainDraft()
                return session
            }
            a = open(); b = open(); c = open()
            collaboration = SessionCollaboration(sessions,
                loadExisting = { session -> session.initialize(load = { db.repo.getConversationById(session.id) }) },
                resources = { settings.localResources(it) }, workspace = { workspaceKey },
                launchJob = { _, body -> scope.launch(start = CoroutineStart.LAZY) { body() } },
                runReceived = { session, saved, guard ->
                    starts++
                    beforeStart()
                    receiverOutcomes += run(session, confirmed = saved, guard = guard)
                },
            )
            a.commitQueuedMessage(QueuedMessage(parts = text("private context"), answer = false))
            a.commitQueuedMessage(QueuedMessage(parts = text("same")))
            block()
        }
    }

    private suspend fun allow(limit: Int = 2) = collaboration.confirm(collaboration.prepare(a.id,
        mapOf("B" to b.id, "C" to c.id), "verify; stop after tests", limit))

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
        guard: PendingTurnStart? = null,
    ) = engine.runTurn(session, Uuid.random().toString(), claim = claim, confirmed = confirmed) { chat ->
        val access = chat.turnAccess(claim = claim)
        val factory = factory(session)
        val turn = factory.createContext(settings.chatInputs(chat), chat,
            live = { settings.liveTurn(session.chat, checkNotNull(chat.config)) }, allowDelegation = access.canDirect, pendingStart = guard)
        val tools = turn.executorsForTurn(!access.canDirect, collaboration.toolFor(session, access, turn))
        val maintenance = SessionContext(session, turn, { bound, messages, prompt, trace ->
            factory.generateCompressionSummary(bound, messages, prompt, trace)
        }, "compressing")
        PreparedTurn(LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
            factory.createAgent(turn, history, session.processingStatus, prepareContext = maintenance::prepare,
                executorTools = tools, validateBudget = maintenance::validateBudget)
        }, resumeTarget = turn.resumeTarget(tools), onDurableStep = maintenance::onDurableStep)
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

    private suspend fun withImage(revoke: Boolean, betweenImages: Boolean = false) {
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
            if (revoke) {
                assertEquals(if (betweenImages) 1 else 0, sent.size)
                assertTrue(receiverOutcomes.single() is TurnOutcome.Failed)
            } else {
                assertEquals(3, sent.size)
                assertTrue(sent.take(2).all { "\"reader\"" in it })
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
        assertNull(collaboration.toolFor(a, a.chat.turnAccess(), turn))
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
        assertEquals(1, a.chat.answer.calls.values.count { it.result?.outcome == LocalResult.Outcome.SUCCESS })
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
        assertEquals(1, db.reopen(b.id).messageNodes.count { it.selectedId == input.id })
        assertEquals(1, starts)
    }

    @Test fun `blank target cannot silently inherit a missing or replaced workspace`() = fixture {
        b.update { it.copy(config = it.config!!.copy(workspaceId = Uuid.random())) }
        b.flush()
        assertTrue(runCatching { allow() }.isFailure)
        workspaceKey = "first"
        allow()
        workspaceKey = "replacement"
        assertEquals(TurnOutcome.Completed, send())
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
                    it is me.rerere.rikkahub.data.model.ModelAttempt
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
        assertEquals(1, db.repo.getConversationById(b.id)!!.messageNodes.count { it.selectedId == call.declaration.id })
        assertEquals(1, starts)
        assertEquals(1, requests.getValue(b.id).size)
    }
}
