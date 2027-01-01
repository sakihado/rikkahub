package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UserOrigin
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.retryPolicy
import me.rerere.rikkahub.data.ai.tools.local.buildDebugReadTool
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.personalInput
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ExecutionStart
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.PendingSupplement
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.model.replyNode
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.repository.HistoryDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.uuid.Uuid

/** Real AgentLoop, tool dispatch fence, session slots and SQLite. Only host scheduling, models,
 * business tools and fault injection are test doubles. No diagnostics or UI listener. */
class SessionCollaborationTest {
    private val model = Model("worker", abilities = listOf(ModelAbility.TOOL))
    private val other = Model("replacement")
    private val provider = ProviderSetting.OpenAI(models = listOf(model, other))
    private val role = Assistant(chatModelId = model.id)
    private val settings = Settings(assistants = listOf(role), chatModelId = model.id, providers = listOf(provider))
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
    private val requests = mutableMapOf<Uuid, MutableList<List<UIMessage>>>()
    private val menus = mutableMapOf<Uuid, MutableList<List<String>>>()
    private var starts = 0
    private var workspaceKey: String? = null
    private var beforeStart: suspend () -> Unit = {}
    private var afterFence: suspend (Conversation) -> Unit = {}
    private var orders = listOf("B")
    private var needsApproval = false
    private var effects = 0
    private fun text(value: String) = listOf(UIMessagePart.Text(value))
    private fun issue(target: String) = UIMessagePart.Tool("same-provider-id", ASSIGN_SESSION,
        """{"target":"$target","task":"same","deliverable":"test result"}""")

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
                    run(session, confirmed = saved, guard = guard)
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
        guard: suspend (Conversation, Boolean) -> Unit = { _, _ -> },
    ) = engine.runTurn(session, Uuid.random().toString(), claim = claim, confirmed = confirmed) { chat ->
        guard(chat, false)
        val access = chat.turnAccess(claim = claim)
        val turn = ChatTurnContext(settings.retryPolicy(), chat, null,
            LocalTurnScope(settings.localResources(chat), chat), bindingIsCurrent = { true }, tools = listOf(
                Tool("write", "local effect", needsApproval = { true }) { effects++; text("ok") },
                buildDebugReadTool { error("no diagnostic read") },
            ))
        val tools = turn.executorsForTurn(!access.canDirect, collaboration.toolFor(session, access))
        val backend = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) =
                emptyFlow<StreamChunk>()
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                val sent = requests.getOrPut(session.id) { mutableListOf() }
                sent.add(messages)
                menus.getOrPut(session.id) { mutableListOf() }.add(params.tools.map { it.name })
                val parts = when {
                    sent.size > 1 -> text("done")
                    session === a -> orders.map(::issue)
                    needsApproval -> List(2) { UIMessagePart.Tool("pending-$it", "write", "{}") }
                    else -> text("received")
                }
                return TextGenerationResult("response", model.modelId, UIMessage.assistant("").copy(parts = parts))
            }
        }
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) = StepRequest(messages, TextGenerationParams(model))
        }
        PreparedTurn(LocalModelBackendAdapter(EmptyCoroutineContext) { history ->
            AgentRequest(backend, provider, history, tools, stream = false,
                checkBinding = { guard(session.chat, true) }) to hooks
        }, resumeTarget = turn.resumeTarget(tools))
    }

    @Test fun `one opening original per local call and no recursive authority on either approval turn`() = fixture {
        assertNull(collaboration.toolFor(a, a.chat.turnAccess()))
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
        assertTrue(requests.getValue(b.id).single().none { "private context" in it.toText() })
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
