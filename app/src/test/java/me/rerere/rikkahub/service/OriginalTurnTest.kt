package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepInput
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.ApprovalGate
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ResumeTarget
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canContinueFromBreakpoint
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.ai.ChatStepHooks
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.GeneratedMediaSaver
import me.rerere.rikkahub.data.ai.PromptCompiler
import me.rerere.rikkahub.data.ai.TurnAttachments
import me.rerere.rikkahub.data.ai.chatParams
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.forStep
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.ai.FakeUsageRecordDAO
import me.rerere.rikkahub.data.ai.UsageRecorder
import me.rerere.rikkahub.data.ai.UsageSource
import me.rerere.rikkahub.data.ai.UsageTag
import me.rerere.rikkahub.data.ai.canResumeOriginal
import me.rerere.rikkahub.data.ai.tools.local.buildAskUserTool
import me.rerere.rikkahub.data.ai.tools.SESSION_STATE
import me.rerere.rikkahub.data.ai.tools.REQUEST_COMPACTION
import me.rerere.rikkahub.data.ai.tools.boundTo
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.repository.HistoryDatabase
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.uuid.Uuid

/** Only the provider, tool capability and fault points are doubles. Every receipt and reopen uses file SQLite. */
class OriginalTurnTest {
    private val a = ProviderSetting.OpenAI(name = "A", apiKey = "never-persist-this")
    private val b = ProviderSetting.Claude(name = "B")
    private val model = Model(modelId = "investigator", abilities = listOf(ModelAbility.TOOL))
    private val engine = TurnEngine()
    private val ledger = FakeUsageRecordDAO()
    private val log = UIMessagePart.Document("file:///test/log.txt", "log.txt")
    private val writeCall = UIMessagePart.Tool("same", "write", "{}")
    private val ask = UIMessagePart.Tool("question", "ask_user",
        """{"questions":[{"id":"q","question":"platform?","options":["Android","Linux"]}]}""")
    private val approve = ToolApprovalState.Approved
    private val answered = ToolApprovalState.Answered("Android")
    private val requests = mutableListOf<List<UIMessage>>()
    private val Conversation.answer get() = checkNotNull(replyNode?.selectedCandidate)
    private lateinit var live: ConversationSession
    private lateinit var database: HistoryDatabase
    private lateinit var scope: CoroutineScope
    private val chat get() = live.committed.value
    private val target get() = checkNotNull(chat.supplementTarget())
    private var fault: (Conversation) -> Unit = {}
    private var after: (Conversation) -> Boolean = { true }
    private var beforeRequest: suspend (StepInput) -> Unit = {}
    private var validate: suspend () -> Unit = {}
    private var retry: RetryPolicy = RetryPolicy.NONE
    private var limit = 10
    private var stream: (suspend FlowCollector<StreamChunk>.() -> Unit)? = null
    private var send: suspend (Int) -> List<UIMessagePart> = { text("done") }
    private var durable: suspend (UIMessage) -> Unit = {}
    private var tools = emptyList<Tool>()
    private var writes = 0
    private var reads = 0
    private fun text(value: String) = listOf(UIMessagePart.Text(value))
    private fun write(approval: Boolean = false) = Tool("write", "write", needsApproval = { approval }) {
        writes++
        emptyList()
    }

    private val provider = object : Provider<ProviderSetting> {
        override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
        override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
            requests += messages
            val parts = send(requests.size)
            return TextGenerationResult("resp-${requests.size}", model.modelId, UIMessage.assistant("").copy(parts = parts),
                usage = TokenUsage(20, 2))
        }
        override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow {
            requests += messages
            checkNotNull(stream).invoke(this)
        }
    }

    private suspend fun open(value: Conversation? = null) {
        val initial = value ?: Conversation.ofId(Uuid.random())
        val base = database.store
        val store = object : ConversationStore by base {
            override suspend fun write(previous: Conversation?, current: Conversation, reason: ConversationWriteReason): Conversation {
                fault(current)
                return base.write(previous, current, reason)
            }
            override suspend fun afterWrite(previous: Conversation?, current: Conversation, removed: RemovedConversationReferences,
                reason: ConversationWriteReason) = after(current)
        }
        live = ConversationSession(initial.id, initial, scope, store, {})
        live.initialize(load = { value }, create = { initial })
        live.tryUpdate { it.recoverInterruptedTurn().takeIf { recovered -> recovered !== it } }?.let { live.flush() }
    }

    private suspend fun reopen(): HistoryCandidate {
        val read = database.reopen(chat.id)
        open(read)
        return chat.answer
    }

    private suspend fun submit(question: String) {
        live.inbox.enqueue(text(question))
        live.commitQueuedMessage((live.inbox.takeNext() as InboxTurn.Message).message)
    }

    private suspend fun turn(
        setting: ProviderSetting = a, resume: Boolean = false, claim: ReplyClaim? = null, regenerate: Uuid? = null,
    ): TurnOutcome = engine.runTurn(live, Uuid.random().toString(), regenerate,
        breakpoint = if (resume) chat.replyNode!!.currentMessage else null, claim = claim,
    ) {
        val recorded = UsageRecorder(ledger, scope).wrap(provider, UsageTag(UsageSource.CHAT, conversationId = chat.id))
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) = error("Aggregate execution")
            override suspend fun prepareStep(input: StepInput, rejected: StepRequest?): StepRequest {
                beforeRequest(input)
                val context = if (rejected != null) emptyList() else listOf(UIMessage.system("optional"))
                return StepRequest(context + input.project(input.history), TextGenerationParams(model))
            }
            override suspend fun pendingParts() = live.inbox.takeNotices()
        }
        PreparedTurn(LocalModelBackendAdapter(EmptyCoroutineContext) { messages ->
            AgentRequest(recorded, setting, messages, tools, stream = stream != null, maxSteps = limit,
                retry = retry, checkBinding = { validate() }) to hooks
        }, resumeTarget = ResumeTarget(setting.executionSource(model), tools), onDurableStep = { durable(it) })
    }

    private fun scenario(block: suspend kotlinx.coroutines.test.TestScope.() -> Unit) = runTest {
        scope = backgroundScope
        HistoryDatabase().use {
            database = it
            it.create()
            open()
            submit("investigate")
            block()
        }
    }

    private fun completed(result: TurnOutcome) {
        if (result is TurnOutcome.Failed) throw result.error
        assertEquals(TurnOutcome.Completed, result)
    }

    @Test fun `investigation with reversed parallel results retry and handover`() = investigation(true)
    @Test fun `same investigation without supplements makes exactly the same calls`() = investigation(false)

    private fun investigation(supplement: Boolean) = scenario {
        val secondDone = CompletableDeferred<Unit>()
        val read = Tool("read", "read", isReadOnly = true, parallelRead = { true }) {
            if (++reads == 1) {
                secondDone.await()
                text("first")
            } else {
                if (supplement) {
                    live.commitSupplement(target, text("Android 16"))!!
                    live.commitSupplement(target, text("trace") + log)!!
                    assertTrue(database.repo.hasFileReference(log.url))
                    live.inbox.enqueue(text("report"))
                }
                text("second")
            }
        }
        tools = listOf(read, write())
        retry = RetryPolicy(1, Duration.ZERO)
        durable = {
            val stored = database.repo.getConversationById(chat.id)!!.answer
            if (stored.originals.filterIsInstance<LocalResult>().size == 1) {
                assertNull(stored.calls.values.first().result)
                assertEquals(text("second"), stored.calls.values.last().result!!.output)
                secondDone.complete(Unit)
            }
            if (stored.calls.values.last().declaration.name == "write" && stored.calls.values.last().result != null) {
                throw CancellationException("stopped after receipt")
            }
        }
        send = { number -> when (number) {
            1 -> listOf(writeCall.copy(toolName = "read"), writeCall.copy(toolName = "read"))
            2 -> {
                if (supplement) live.commitSupplement(target, text("too late"))!!
                throw IOException("lost request response")
            }
            3 -> listOf(writeCall)
            4 -> text("conclusion")
            else -> error("extra request")
        } }
        assertTrue(runCatching { turn() }.exceptionOrNull() is CancellationException)
        if (supplement) assertEquals(text("report"), live.inbox.state.value.messages.single().parts)
        val saved = reopen()
        assertEquals(AssistantStopReason.CANCELLED, saved.settlement!!.reason)
        assertEquals(if (supplement) listOf(text("too late")) else emptyList<Any>(), saved.returnedInputs.map { it.parts })
        for (input in requests.drop(1)) {
            assertEquals(listOf(text("first"), text("second")), input.flatMap { it.getTools() }.map { it.output })
            assertEquals(if (supplement) listOf("Android 16", "trace") else emptyList(), input.drop(3).map { it.toText() })
        }
        durable = {}
        completed(turn(b, resume = true))
        runCurrent()
        val final = reopen()
        val facts = final.originals
        val attempts = facts.filterIsInstance<ModelAttempt>()
        val responses = facts.filterIsInstance<ModelResponse>()
        val steps = facts.filterIsInstance<ModelStep>()
        assertEquals(4, requests.size)
        assertEquals(4, attempts.size)
        assertEquals(attempts[1].stepId, attempts[2].stepId)
        assertEquals(attempts[1].id, facts.filterIsInstance<AttemptFailure>().single().attemptId)
        assertEquals(listOf("resp-1", "resp-3", "resp-4"), responses.map { it.protocolId })
        assertEquals(listOf(2, 1, 0), responses.map { it.blocks.count { block -> block is ResponseBlock.Call } })
        assertEquals(listOf(a.id, a.id, b.id), steps.map { it.source.providerId })
        assertEquals(2, steps.distinctBy { it.executionId }.size)
        assertEquals(steps.map { it.id }, responses.map { it.stepId })
        assertEquals(attempts.filterIndexed { i, _ -> i != 1 }.map { it.usageRecordId }, ledger.records.map { it.id })
        assertEquals(3, facts.filterIsInstance<LocalResult>().size)
        assertEquals(listOf(text("second"), text("first"), emptyList()), facts.filterIsInstance<LocalResult>().map { it.output })
        assertEquals(3, final.calls.size)
        assertEquals(1, writes)
        assertEquals(2, reads)
        assertEquals(saved.id, final.id)
        val extras = facts.filterIsInstance<HistoryInput>()
        assertEquals(if (supplement) 2 else 0, extras.size)
        assertEquals(extras.map { it.id }, steps[1].supplements)
        if (supplement) {
            assertTrue(log.url in chat.attachmentUrls())
            assertEquals(listOf("optional", "investigate", "", "Android 16", "trace", ""), requests.last().map { it.toText() })
        }
        assertFalse(facts.toString().contains(a.apiKey))
    }

    @Test fun `first stream stop is settled text and not a response or recovery point`() = interrupted(true)
    @Test fun `first stream reset is settled text with failure attribution`() = interrupted(false)

    private fun interrupted(stop: Boolean) = scenario {
        stream = {
            emit(StreamChunk.TextStart("t"))
            emit(StreamChunk.TextDelta("t", "second point"))
            delay(10)
            if (stop) awaitCancellation() else throw IOException("reset")
        }
        if (stop) {
            val worker = launch { turn() }
            runCurrent()
            assertEquals("second point", live.preview.value!!.message.toText())
            assertTrue(database.repo.getConversationById(chat.id)!!.answer.originals.none { it is ModelResponse })
            worker.cancelAndJoin()
        } else assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        val reason = if (stop) AssistantStopReason.CANCELLED else AssistantStopReason.ERROR
        assertEquals(reason, saved.settlement!!.reason)
        assertEquals("second point", saved.settlement!!.interruptedText)
        assertEquals(a.id, saved.execution!!.source.providerId)
        assertEquals(stop, saved.originals.filterIsInstance<AttemptFailure>().single().cancelled)
        assertTrue(saved.originals.none { it is ModelResponse })
        assertFalse(saved.canResumeOriginal())
        assertFalse(chat.currentMessages.last().canContinueFromBreakpoint())
        assertTrue(turn(resume = true) is TurnOutcome.Failed)
        assertEquals(1, requests.size)
    }

    @Test fun `stream retry replaces failed preview and records usage against each attempt`() = scenario {
        retry = RetryPolicy(1, Duration.ZERO)
        stream = {
            emit(StreamChunk.TextStart("t"))
            emit(StreamChunk.TextDelta("t", if (requests.size == 1) "discard" else "keep"))
            emit(StreamChunk.Usage(TokenUsage(42, requests.size)))
            delay(2)
            if (requests.size == 1) throw IOException("reset")
            emit(StreamChunk.Finish("stop", "id"))
        }
        completed(turn())
        runCurrent()
        val saved = reopen()
        assertFalse(saved.originals.toString().contains("discard"))
        assertEquals("keep", chat.currentMessages.last().toText())
        assertEquals("id", saved.originals.filterIsInstance<ModelResponse>().single().protocolId)
        assertEquals(saved.originals.filterIsInstance<ModelAttempt>().map { it.usageRecordId }, ledger.records.map { it.id })
    }

    @Test fun `gateway rejection before first byte is not an input retry or fake reply`() = scenario {
        stream = { throw HttpException("private body", "context_length_exceeded", 502) }
        retry = RetryPolicy.NETWORK
        assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        val failed = saved.originals.filterIsInstance<AttemptFailure>().single()
        assertEquals(502, failed.httpStatus)
        assertEquals("context_length_exceeded", failed.serviceCode)
        assertFalse(saved.originals.toString().contains("private body"))
        assertTrue(saved.originals.none { it is ModelResponse })
        assertNull(saved.settlement!!.interruptedText)
        assertTrue(chat.currentMessages.last().parts.isEmpty())
        assertEquals(1, requests.size)
    }

    @Test fun `later reset never dispatches parseable partial call or saves a second preview`() = scenario {
        tools = listOf(write())
        stream = {
            emit(StreamChunk.TextStart("t"))
            emit(StreamChunk.TextDelta("t", if (requests.size == 1) "confirmed" else "discard"))
            emit(StreamChunk.ToolCallStart("p", "write"))
            emit(StreamChunk.ToolCallDelta("p", inputDelta = "{}"))
            emit(StreamChunk.ToolCallEnd("p"))
            if (requests.size == 1) emit(StreamChunk.Finish("tool_calls")) else {
                delay(10)
                throw IOException("connection lost")
            }
        }
        assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        assertEquals(1, writes)
        assertEquals(LocalResult.Outcome.SUCCESS, saved.calls.values.single().result!!.outcome)
        assertEquals("confirmed", chat.currentMessages.last().toText())
        assertFalse(saved.originals.toString().contains("discard"))
        assertTrue(saved.canResumeOriginal())
    }

    @Test fun `failed write fence dispatches nothing and is not an unknown receipt`() = scenario {
        tools = listOf(write())
        send = { listOf(writeCall) }
        database.sql("""CREATE TEMP TRIGGER fail_write BEFORE INSERT ON history_original
            WHEN instr(NEW.payload, '"dispatch"') > 0 BEGIN SELECT RAISE(ABORT, 'write fence'); END""")
        assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        assertEquals(0, writes)
        assertNull(saved.calls.values.single().dispatch)
        assertEquals(1, requests.size)
    }

    @Test fun `lost write receipt stays unknown across restart and explicit resume never retries it`() = scenario {
        tools = listOf(write().copy(execute = { writes++; throw IOException("reply lost") }))
        send = { if (it == 1) listOf(writeCall) else text("check outcome") }
        assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        val call = saved.calls.values.single()
        assertTrue(call.unknown)
        assertNull(call.result)
        assertEquals(1, writes)
        tools = listOf(write())
        completed(turn(resume = true))
        assertTrue(reopen().calls.values.single().unknown)
        assertEquals(1, writes)
    }

    @Test fun `result acknowledged before derived index failure is never dispatched again`() = scenario {
        tools = listOf(write())
        send = { if (it == 1) listOf(writeCall) else text("done") }
        var failed = false
        after = { failed = true; false }
        completed(turn())
        assertTrue(failed)
        val saved = reopen()
        assertEquals(LocalResult.Outcome.SUCCESS, saved.calls.values.single().result!!.outcome)
        assertTrue(turn(resume = true) is TurnOutcome.Failed)
        assertEquals(1, writes)
        assertEquals(2, requests.size)
    }

    @Test fun `approval waits for all siblings and transfers supplements only to the exact successor`() = scenario {
        tools = listOf(buildAskUserTool(), write(approval = true))
        send = { if (it == 1) listOf(ask, writeCall) else text("ok") }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val waiting = target
        val (question, write) = chat.pendingToolCalls
        live.commitSupplement(waiting, text("after batch") + log)!!
        assertTrue(engine.resolveToolApproval(live, question.approvalId, answered) { error("too early") })
        val restored = reopen()
        assertEquals(write.approvalId, chat.pendingToolCalls.single().approvalId)
        assertEquals(answered, restored.calls.values.first().approval)
        assertEquals(ask.input, restored.calls.values.first().declaration.arguments)
        assertTrue(restored.calls.values.all { it.result == null })
        assertFalse(engine.resolveToolApproval(live, question.approvalId, answered) { error("late") })
        assertTrue(engine.resolveToolApproval(live, write.approvalId, approve) { claim -> completed(turn(claim = claim)) })
        val final = reopen()
        assertEquals(1, writes)
        assertEquals(2, requests.size)
        assertEquals("after batch", requests.last().last().toText())
        assertEquals(text("Android"), final.calls.values.first().result!!.output)
        assertEquals(2, final.originals.filterIsInstance<ExecutionStart>().size)
        assertTrue(final.pending.isEmpty())
        assertNull(live.commitSupplement(waiting, text("late")))
    }

    @Test fun `handover preserves an answer but closes its sibling and cannot rebind A after B`() = scenario {
        tools = listOf(buildAskUserTool(), write(approval = true))
        send = { when (it) {
            1 -> listOf(ask, writeCall)
            2 -> listOf(writeCall)
            else -> text("handover")
        } }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val old = target
        live.commitSupplement(old, text("for A"))!!
        val (question, write) = chat.pendingToolCalls
        assertTrue(engine.resolveToolApproval(live, question.approvalId, answered) { error("sibling still pending") })
        val initial = reopen()
        val branch = chat.fork(initial.id, emptySet()) { it }!!
        assertFalse(branch.isAwaitingToolApproval)
        assertNull(branch.withToolApproval(write.approvalId, approve))
        assertEquals(ReplyContinuation.HANDOVER, chat.continuation(b.executionSource(model)))
        assertTrue(turn(b, resume = true) is TurnOutcome.AwaitingApproval)
        val middle = reopen()
        val second = chat.pendingToolCalls.single()
        assertNotEquals(write.approvalId, second.approvalId)
        assertNull(live.commitSupplement(old, text("late")))
        assertFalse(engine.resolveToolApproval(live, write.approvalId, approve) { error("late") })
        assertEquals(answered, middle.calls.values.first().approval)
        assertEquals(text("for A"), middle.returnedInputs.single().parts)
        assertTrue(middle.calls.values.take(2).all { it.retired && it.result == null })
        completed(turn(a, resume = true))
        val final = reopen()
        assertEquals(initial.id, final.id)
        assertTrue(final.calls.values.all { it.retired })
        assertEquals(0, writes)
        assertFalse(requests.drop(1).flatten().any { it.toText() == "for A" })
    }

    @Test fun `regenerate early node approve after reopen without consuming later messages or old inputs`() = scenario {
        tools = listOf(write(approval = true))
        send = { when (it) {
            1 -> { live.commitSupplement(target, text("old only")); text("original") }
            2 -> text("later")
            3 -> listOf(writeCall)
            else -> text("replacement")
        } }
        completed(turn())
        val old = chat.answer
        val node = chat.replyNode!!.id
        submit("suffix")
        completed(turn())
        val tail = chat.answer
        assertTrue(turn(regenerate = node) is TurnOutcome.AwaitingApproval)
        val proposal = reopen()
        val card = chat.pendingToolCalls.single()
        live.commitSupplement(target, text("early only"))!!
        assertTrue(engine.resolveToolApproval(live, card.approvalId, approve) { completed(turn(claim = it)) })
        assertEquals(tail, reopen())
        val candidates = chat.messageNodes[1].candidates!!
        assertEquals(old, candidates.first())
        assertEquals(proposal.id, candidates.last().id)
        assertEquals(1, writes)
        assertEquals("early only", requests.last().last().toText())
        assertFalse(requests.drop(2).flatten().any { it.toText() in listOf("old only", "later", "suffix") })
        assertFalse(engine.resolveToolApproval(live, card.approvalId, approve) { error("late approval") })
    }

    @Test fun `revoked capability is rejected instead of consuming an old approval`() = scenario {
        tools = listOf(write(true).copy(executionScope = "original"))
        send = { if (it == 1) listOf(writeCall) else text("denied") }
        assertTrue(turn() is TurnOutcome.AwaitingApproval)
        val card = chat.pendingToolCalls.single()
        tools = listOf(write(true).copy(executionScope = "different"))
        engine.resolveToolApproval(live, card.approvalId, approve) { completed(turn(claim = it)) }
        val call = reopen().calls.values.single()
        assertEquals(approve, call.approval)
        assertEquals(LocalResult.Outcome.DENIED, call.result!!.outcome)
        assertNull(call.dispatch)
        assertEquals(0, writes)
    }

    @Test fun `limit leaves unsent supplements retrievable without starting a new model step`() = scenario {
        tools = listOf(write())
        limit = 1
        send = { live.commitSupplement(target, text("missed") + log)!!; listOf(writeCall) }
        assertEquals(TurnOutcome.StepLimitReached, turn())
        assertEquals(text("missed") + log, reopen().returnedInputs.single().parts)
        assertEquals(1, requests.size)
        assertTrue(database.repo.hasFileReference(log.url))
    }

    @Test fun `last response returns inputs no extra request and queued messages remain independent`() = scenario {
        send = {
            val first = live.commitSupplement(target, text("pending"))!!
            live.commitSupplement(target, text("edit") + log, first)!!
            assertNull(live.commitSupplement(target, null, first))
            live.inbox.enqueue(text("ordinary"))
            text("done")
        }
        completed(turn())
        assertEquals(text("ordinary"), live.inbox.state.value.messages.single().parts)
        val saved = reopen()
        assertEquals(text("edit") + log, saved.returnedInputs.single().parts)
        assertTrue(saved.originals.filterIsInstance<HistoryInput>().isEmpty())
        assertEquals(1, requests.size)
    }

    @Test fun `withdrawal while preparing defeats a frozen snapshot`() = unsent("withdraw")
    @Test fun `edit while preparing cannot dispatch the previous revision`() = unsent("edit")
    @Test fun `local input failure never dispatches and returns attachment`() = unsent("blocked")
    @Test fun `stop during input preparation leaves original user material retrievable`() = unsent("stop")
    @Test fun `revocation after durable input commit returns it without applying it to a later turn`() = unsent("revoked")
    @Test fun `input persistence fault cannot be mistaken for network retry`() = unsent("disk")

    private fun unsent(mode: String) = scenario {
        retry = RetryPolicy.NETWORK
        tools = listOf(write())
        send = {
            live.commitSupplement(target, text("withheld") + log)!!
            listOf(writeCall)
        }
        val preparing = CompletableDeferred<Unit>()
        beforeRequest = { input ->
            if (input.selected.isNotEmpty()) {
                assertFalse(input.history.toString().contains("withheld"))
                assertTrue(database.repo.hasFileReference(log.url))
                val previous = input.selected.single()
                when (mode) {
                    "withdraw" -> live.commitSupplement(target, null, previous)!!
                    "edit" -> live.commitSupplement(target, text("changed"), previous)!!
                    "stop" -> { preparing.complete(Unit); awaitCancellation() }
                    "blocked" -> error("blocked locally")
                    "revoked" -> validate = { error("authorization changed") }
                    "disk" -> fault = { value ->
                        if (value.answer.originals.last() is ModelAttempt) {
                            fault = {}
                            throw IOException("disk")
                        }
                    }
                }
            }
        }
        if (mode == "stop") {
            val worker = launch { turn() }
            preparing.await()
            worker.cancelAndJoin()
        } else assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        assertEquals(1, requests.size)
        assertEquals(AttemptFailure.Progress.NOT_SENT, saved.originals.filterIsInstance<AttemptFailure>().single().progress)
        val returned = saved.returnedInputs
        when (mode) {
            "withdraw" -> assertTrue(returned.isEmpty())
            "edit" -> assertEquals(text("changed"), returned.single().parts)
            else -> {
                assertEquals(text("withheld") + log, returned.single().parts)
                assertTrue(log.url in chat.attachmentUrls())
            }
        }
        beforeRequest = {}
        validate = {}
        send = { text("fresh") }
        completed(turn(resume = true))
        assertFalse(requests.last().toString().contains("withheld"))
        assertEquals(1, writes)
    }

    @Test fun `timeout after dispatch stays uncertain and is not forwarded on resume`() = scenario {
        tools = listOf(write())
        send = {
            if (it == 1) {
                live.commitSupplement(target, text("uncertain") + log)!!
                listOf(writeCall)
            } else throw java.net.SocketTimeoutException("no receipt")
        }
        assertTrue(turn() is TurnOutcome.Failed)
        val saved = reopen()
        assertEquals(InputDelivery.UNKNOWN, saved.delivery(saved.originals.filterIsInstance<ModelStep>().last()))
        assertTrue(saved.returnedInputs.isEmpty())
        assertEquals(2, requests.size)
        send = { text("check") }
        completed(turn(b, resume = true))
        assertFalse(requests.last().toString().contains("uncertain"))
        assertEquals(1, writes)
    }

    @Test fun `explicit rejection recompiles the same step without draining new supplements`() = scenario {
        tools = listOf(write())
        var checks = 0
        validate = { checks++ }
        send = { when (it) {
            1 -> { live.commitSupplement(target, text("first"))!!; listOf(writeCall) }
            2 -> {
                live.commitSupplement(target, text("late"))!!
                throw HttpException("too long", "context_length_exceeded", 400)
            }
            else -> text("ok")
        } }
        completed(turn())
        val saved = reopen()
        assertEquals(3, checks)
        assertEquals(requests[1].drop(1), requests[2])
        assertEquals("first", requests[2].last().toText())
        assertEquals(text("late"), saved.returnedInputs.single().parts)
        assertEquals(1, saved.originals.filterIsInstance<HistoryInput>().size)
        assertEquals(2, saved.originals.filterIsInstance<ModelStep>().size)
        assertEquals(3, saved.originals.filterIsInstance<ModelAttempt>().size)
    }

    @Test fun `real compiler transforms and meters a supplement without publishing it to maintenance`() = scenario {
        val assistant = Assistant(id = chat.assistantId, chatModelId = model.id)
        val settings = Settings(assistants = listOf(assistant), assistantId = assistant.id,
            providers = listOf(a.copy(models = listOf(model))))
        live.update { it.bindConfig(settings) }
        val file = java.nio.file.Files.createTempFile("supplement", ".txt").toFile()
        val content = "isolated log ".repeat(400)
        val doc = log.copy(url = file.toPath().toUri().toString())
        try {
            file.writeText(content)
            val measured = mutableListOf<Int>()
            val delivered = mutableListOf<List<UIMessage>>()
            val read = Tool("read", "read", isReadOnly = true) {
                live.commitSupplement(target, text("Android 16") + doc)!!
                text("result")
            }
            send = { if (it == 1) listOf(
                writeCall.copy(toolName = "read"),
                writeCall.copy(toolName = SESSION_STATE, input = """{"action":"update","progress":"read completed"}"""),
                writeCall.copy(toolName = REQUEST_COMPACTION, input = """{"reason":"finish","focus":"logs"}"""),
            ) else text("summary") }
            completed(engine.runTurn(live, "measured") { source ->
                val local = LocalTurnScope(settings.localResources(source), source)
                val compiler = PromptCompiler("system", null, null, TurnAttachments(local.binding.target.capabilities,
                    render = { _, _, _, _ -> error("unexpected render") }, ocr = { error("unexpected OCR") },
                    read = { _, input -> input.readText() }))
                fun current() = ContextHistory(chat) to live.replyMessageId.value
                val note = local.toolBinding(SESSION_STATE)
                val compact = local.toolBinding(REQUEST_COMPACTION, local.compaction.execution)
                val executors = listOf(read, local.sessionState.definition(note, ::current).boundTo(note) { true },
                    local.compaction.definition(compact, ::current).boundTo(compact) { true })
                val context = ChatTurnContext(RetryPolicy.NONE, source, compiler, local,
                    { local.requestCurrent(settings.localResources(chat, local.choices), chat) }, executors)
                val maintenance = SessionContext(live, context, { _, _, _, _ -> error("unexpected summary") }, "summary",
                    onPrepared = { step, budget, history ->
                        assertFalse(history.branch.toString().contains("Android 16"))
                        measured += budget.localTokens
                        delivered += step.messages
                    })
                val hooks = ChatStepHooks(GeneratedMediaSaver { error("unexpected media") }, live.inbox::takeNotices,
                    prepareOriginal = { input, rejected ->
                        val project = compiler.preparation(context.providerSetting, context.chatParams(executors), null, context.meter)
                        maintenance.prepare(input.history, rejected) { projection -> project(projection.forStep(input)) }
                    }) { _, _ -> error("unexpected aggregate") }
                PreparedTurn(LocalModelBackendAdapter(EmptyCoroutineContext) { messages ->
                    AgentRequest(provider, context.providerSetting, messages, executors, stream = false,
                        checkBinding = { maintenance.validateBudget() }) to hooks
                }, resumeTarget = context.resumeTarget(executors), onDurableStep = maintenance::onDurableStep)
            })
            assertEquals(2, delivered.size)
            assertEquals(delivered, requests)
            assertTrue(content in delivered.last().last().toText())
            assertTrue(measured.last() > measured.first() + 500)
            val stored = reopen()
            assertEquals(doc, stored.originals.filterIsInstance<HistoryInput>().single().parts.last())
            assertEquals("read completed", chat.contextState.work.single().patch.progress)
            assertTrue(stored.calls.values.all { it.result?.outcome == LocalResult.Outcome.SUCCESS })
        } finally {
            file.delete()
        }
    }

    @Test fun `crash after a write before receipt retains durable unknown and ignores late result`() = scenario {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        tools = listOf(write().copy(execute = {
            writes++
            entered.complete(Unit)
            release.await()
            text("late result")
        }))
        send = { listOf(writeCall) }
        val old = live
        val worker = async { turn() }
        entered.await()
        val original = target
        // No orderly terminal flush. A new owner sees only what SQLite acknowledged.
        val saved = reopen()
        assertTrue(saved.calls.values.single().unknown)
        assertEquals(AssistantStopReason.ERROR, saved.settlement!!.reason)
        assertNull(live.commitSupplement(original, text("old execution")))
        assertFalse(live === old)
        release.complete(Unit)
        assertTrue(worker.await() is TurnOutcome.Failed)
        assertEquals(saved, reopen())
        assertEquals(1, writes)
    }

    @Test fun `capability revoked during dispatch barrier never reaches tool`() = scenario {
        var allowed = true
        tools = listOf(write().copy(approvalPolicy = {
            if (allowed) ApprovalGate.Requirement.Allow else ApprovalGate.Requirement.Reject("revoked")
        }))
        fault = { if (it.replyNode?.selectedCandidate?.originals?.lastOrNull() is CallDispatch) allowed = false }
        send = { if (it == 1) listOf(writeCall) else text("denied") }
        completed(turn())
        assertEquals(0, writes)
        assertEquals(LocalResult.Outcome.DENIED, reopen().calls.values.single().result!!.outcome)
    }

    @Test fun `identical tool retry has independent local identity and cannot adopt failed result`() = scenario {
        tools = listOf(Tool("read", "read", isReadOnly = true) {
            if (++reads == 1) error("private failure")
            emptyList()
        })
        send = { if (it <= 2) listOf(writeCall.copy(toolName = "read")) else text("ok") }
        completed(turn())
        val calls = reopen().calls.values.toList()
        assertEquals(2, reads)
        assertNotEquals(calls[0].declaration.id, calls[1].declaration.id)
        assertEquals(LocalResult.Outcome.FAILED, calls[0].result!!.outcome)
        assertFalse(calls[0].result.toString().contains("private failure"))
        assertEquals(LocalResult.Outcome.SUCCESS, calls[1].result!!.outcome)
        assertTrue(calls[1].result!!.output.isEmpty())
    }

    @Test fun `switching away while a response is in flight returns the hidden inbox and rejects stale callbacks`() = scenario {
        completed(turn())
        val node = chat.replyNode!!.id
        val previous = chat.answer
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        tools = listOf(write())
        send = {
            entered.complete(Unit)
            release.await()
            listOf(writeCall)
        }
        val worker = async { turn(regenerate = node) }
        entered.await()
        val old = target
        live.commitSupplement(old, text("mine") + log)!!
        live.update { it.selectBranch(node, 0) }
        live.flush()
        assertNull(live.commitSupplement(old, text("too late")))
        release.complete(Unit)
        assertTrue(worker.await() is TurnOutcome.Failed)
        assertEquals(previous, reopen())
        val hidden = chat.replyNode!!.candidates!!.last()
        assertEquals(old.replyId, hidden.id)
        assertEquals(text("mine") + log, hidden.returnedInputs.single().parts)
        assertEquals(AssistantStopReason.CANCELLED, hidden.settlement!!.reason)
        assertTrue(hidden.calls.isEmpty())
        assertEquals(0, writes)
    }

    @Test fun `a later model step sees only its own newly selected inputs and regeneration starts clean`() = scenario {
        tools = listOf(write())
        send = { if (it <= 2) listOf(writeCall) else text("answer") }
        beforeRequest = {
            if (requests.size < 2) live.commitSupplement(target, text("extra ${requests.size}"))!!
        }
        completed(turn())
        val previous = reopen()
        assertEquals(listOf(0, 1, 1), previous.originals.filterIsInstance<ModelStep>().map { it.supplements.size })
        assertEquals(listOf("extra 0", "extra 1"), requests[2].map { it.toText() }.filter { it.startsWith("extra") })
        val node = chat.replyNode!!.id
        completed(turn(regenerate = node))
        assertFalse(requests.last().any { it.toText().startsWith("extra") })
        live.update { it.selectBranch(node, 0) }
        live.flush()
        assertEquals(previous, reopen())
        submit("next")
        completed(turn())
        assertEquals(listOf("extra 0", "extra 1"), requests.last().map { it.toText() }.filter { it.startsWith("extra") })
    }
}
