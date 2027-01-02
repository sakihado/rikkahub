package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.model.WorkDecision
import me.rerere.ai.agent.runAgent
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UserOrigin
import me.rerere.ai.ui.OriginalSite
import me.rerere.rikkahub.service.markDebugSource
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.bodyRef
import me.rerere.rikkahub.data.ai.history.partRef
import me.rerere.rikkahub.data.ai.history.evidence
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.tools.SESSION_STATE
import me.rerere.rikkahub.data.ai.tools.SessionStateTool
import me.rerere.rikkahub.data.ai.tools.boundTo
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryTool
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.WorkChange
import me.rerere.rikkahub.data.model.WorkPatch
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.toDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.time.Clock
import kotlin.uuid.Uuid

class SessionWorkTest {
    @get:Rule val temp = TemporaryFolder()
    private val question = UIMessage.user("use blue")
    private val tool = UIMessagePart.Tool("read", "read", "{}", listOf(UIMessagePart.Text("blob".repeat(2000))), stepIndex = 1)
    private val old = UIMessage.assistant("").copy(parts = listOf(tool), committedPartCount = 1)
    private val ref = historyRef(old.id, tool)
    private val initial = ContextHistory(listOf(question, old, UIMessage.user("start")),
        ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 1)))

    @Test
    fun `real exclusive calls stage only at dispatch and publish each durable result in the same model step`() = runTest {
        var state = initial.editAgreement("user rule", true, initial.branchVersion)
        var committed = ContextHistory(initial.original, state)
        val host = SessionStateTool()
        val definition = host.definition("bound") { committed to committed.branch.last().id }.boundTo("bound") { true }
        val calls = listOf(
            """{"action":"view"}""",
            """{"action":"activate","ref":"call:read,${question.bodyRef()}"}""",
            """{"action":"release","ref":"${question.bodyRef()}"}""",
            """{"action":"update","confirmed":"blue","source":"${question.bodyRef()}","proposed":"maybe mint","progress":"done A"}""",
        )
        val model = Model(modelId = "fixture")
        var steps = 0
        val provider = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) =
                error("stream required")
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> {
                if (steps++ == 0) {
                    calls.forEachIndexed { i, input ->
                        emit(StreamChunk.ToolCallStart("id$i", SESSION_STATE))
                        emit(StreamChunk.ToolCallDelta("id$i", inputDelta = input))
                        emit(StreamChunk.ToolCallEnd("id$i"))
                    }
                } else {
                    assertEquals(3, state.work.size)
                    assertTrue(messages.last().isSynthetic)
                    val note = messages.filter { it.isSynthetic }.joinToString { it.toText() }
                    for (field in listOf("user rule", "Confirmed (${question.bodyRef()}): blue", "Proposed only: maybe mint", "done A", ref)) {
                        assertTrue(note, field in note)
                    }
                    emit(StreamChunk.TextStart("done"))
                    emit(StreamChunk.TextDelta("done", "done"))
                }
                emit(StreamChunk.Finish("stop"))
            }
        }
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) = StepRequest(
                ContextProjection(ContextHistory(messages, state)).render(), TextGenerationParams(model),
            )
            override suspend fun onCheckpoint(message: UIMessage) {
                committed = ContextHistory(initial.original + message, state)
                val change = host.committed(message, committed)
                if (change != null) {
                    assertEquals(1, message.stepCount)
                    assertTrue(message.getTools()[change.throughParts - 1].isExecuted)
                    state = state.copy(work = state.work + change)
                    committed = ContextHistory(committed.original, state)
                }
                assertNull(SessionStateTool().committed(message, committed))
            }
        }
        runAgent(AgentRequest(provider, ProviderSetting.OpenAI(), initial.original, listOf(definition)), hooks).last()
        assertEquals(2, steps)
        assertEquals(listOf(2, 3, 4), state.work.map { it.throughParts })
        assertEquals(setOf(ref), committed.work.active)
        val reloaded = ContextHistory(committed.original, readContext(JsonInstant.encodeToString(state), emptyList()))
        assertEquals(committed.work, reloaded.work)
        assertEquals(calls, committed.branch.last().getTools().map { it.input })
        assertFalse(JsonInstant.encodeToString(committed.branch.last().toDto()).contains("maybe mint"))
        assertFalse(committed.modelBranch.evidence().any { it.name == SESSION_STATE })
        val excluded = committed.applyCommand(ContextCommand(question.id, committed.statusFor(question.id)!!.version,
            ContextAction.EXCLUDE), null)
        assertTrue(excluded.state.work.isEmpty())
        assertFalse(JsonInstant.encodeToString(ContextProjection(excluded).render()).contains("maybe mint"))
        assertTrue(excluded.work.agreement!!.locked)
    }

    @Test
    fun `a retired ask_user answer is searchable and can confirm work without a fabricated result`() = runTest {
        val answer = UIMessagePart.Tool("ask", "ask_user", "{}", retired = true,
            approvalState = ToolApprovalState.Answered("use orange"))
        val prefix = listOf(answer, answer.copy(toolName = "debug_action"),
            answer.copy(toolCallId = "grant", approvalState = ToolApprovalState.Approved))
        val id = Uuid.random()
        fun update(index: Int) = UIMessagePart.Tool("note", SESSION_STATE,
            """{"action":"update","confirmed":"orange","source":"${partRef(id, index)}"}""",
            executionScope = "bound", startedAt = Clock.System.now(), outcomeUnknown = true)
        fun history(note: UIMessagePart.Tool) = ContextHistory(initial.original + UIMessage.assistant("").copy(
            id = id, parts = prefix + note, committedPartCount = prefix.size + 1), initial.state)
        val host = SessionStateTool()
        var live = history(update(0))
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(temp.root), Uuid.random()) { live.modelBranch }
        val page = reader.read(partRef(id, 0))
        assertTrue("use orange" in page.content)
        assertEquals(page.ref, reader.search("orange", tool = "ask_user").hits.single().ref)
        val definition = host.definition("bound") { live to id }
        for (index in listOf(1, 2)) {
            val bad = update(index)
            live = history(bad)
            assertTrue(runCatching { definition.execute(bad.inputAsJson()) }.isFailure)
            assertFalse(host.awaitingResult)
        }
        val call = update(0)
        live = history(call)
        val receipt = definition.execute(call.inputAsJson())
        live = history(call.copy(output = receipt, outcomeUnknown = false, finishedAt = Clock.System.now()))
        val change = checkNotNull(host.committed(live.original.last(), live))
        assertEquals(WorkPatch(confirmed = "orange", source = page.ref), change.patch)
        assertFalse(live.original.last().getTools().first().isExecuted)
    }

    @Test fun `authored USER cannot back a confirmed decision by direct ref or last user`() = runTest {
        val role = Assistant(presetMessages = listOf(question))
        val chat = Settings(assistants = listOf(role)).newConversation(Uuid.random(), role.id, null)
        val authored = ContextHistory(chat).branch.single()
        for (source in listOf("last_user", authored.bodyRef())) {
            val host = SessionStateTool()
            val call = UIMessagePart.Tool("one", SESSION_STATE,
                """{"action":"update","confirmed":"blue","source":"$source"}""",
                executionScope = "bound", startedAt = Clock.System.now(), outcomeUnknown = true)
            val reply = UIMessage.assistant("").copy(parts = listOf(call), committedPartCount = 1)
            val history = ContextHistory(listOf(authored, reply), initial.state)
            val definition = host.definition("bound") { history to reply.id }
            assertTrue(runCatching { definition.execute(call.inputAsJson()) }.isFailure)
            assertFalse(host.awaitingResult)
        }
    }

    @Test
    fun `preview mirror stale receipt and a decision without user evidence never write a note`() = runTest {
        val host = SessionStateTool()
        val call = UIMessagePart.Tool("one", SESSION_STATE, """{"action":"update","goal":"work"}""",
            executionScope = "bound", startedAt = Clock.System.now(), outcomeUnknown = true)
        val reply = UIMessage.assistant("").copy(parts = listOf(call), committedPartCount = 1)
        var current = reply
        fun history() = ContextHistory(initial.original + current, initial.state)
        val definition = host.definition("bound") { history() to current.id }
        suspend fun reject(part: UIMessagePart.Tool, committed: Int = 1) {
            current = reply.copy(parts = listOf(part), committedPartCount = committed)
            assertTrue(runCatching { definition.execute(part.inputAsJson()) }.isFailure)
            assertFalse(host.awaitingResult)
        }
        reject(call, 0)
        reject(call.copy(owner = ToolExecutionOwner.ACP_REMOTE_AGENT))
        reject(call.copy(executionScope = "another"))
        reject(call.copy(input = """{"action":"update","confirmed":"assumed","source":"$ref"}"""))
        reject(call.copy(input = """{"action":"activate","ref":"t:missing"}"""))
        current = reply
        val receipt = definition.execute(call.inputAsJson())
        assertTrue(host.awaitingResult)
        assertTrue(history().state.work.isEmpty())
        val result = call.copy(output = receipt, outcomeUnknown = false, finishedAt = Clock.System.now())
        current = reply.copy(parts = listOf(result.copy(toolCallId = "other")))
        assertNull(host.committed(current, history()))
        current = reply.copy(parts = listOf(result))
        assertNull(host.committed(current, history()))
    }

    @Test
    fun `a rejected session change tells the agent how to retry without replaying the stack or the patch`() {
        fun receipt(message: String): UIMessagePart.Tool {
            val error = "[java.lang.IllegalArgumentException] $message\nprivate stack"
            val result = JsonInstant.encodeToString(mapOf("error" to error))
            val call = UIMessagePart.Tool("s", SESSION_STATE, """{"action":"activate","ref":"private draft"}""",
                listOf(UIMessagePart.Text(result)))
            val h = ContextHistory(listOf(question, UIMessage.assistant("").copy(parts = listOf(call))), initial.state)
            return h.active.last().getTools().single()
        }
        val full = receipt("Release an older reference first")
        assertTrue("Release an older reference first" in full.output.toString())
        assertFalse("private" in full.toString())
        assertFalse("private" in receipt("private failure").toString())
    }

    private fun ContextHistory.change(patch: WorkPatch): ContextHistory {
        val count = branch.last().parts.size
        val entry = WorkChange(ids, count, checkNotNull(workSources.version(count)), patch)
        return ContextHistory(original, state.copy(work = state.work + entry))
    }

    @Test
    fun `prefix versions isolate alternatives and future notes while locked agreements survive phase changes`() {
        val base = ContextHistory(initial.original.take(2), initial.state)
        val a = ContextHistory(base.original, base.editAgreement("A", true, base.branchVersion))
            .change(WorkPatch(goal = "phase A", activate = ref))
        val other = UIMessage.assistant("alternative")
        val b = ContextHistory(listOf(question, other), a.state)
        assertNull(b.work.prompt())
        val switched = ContextHistory(b.original, b.editAgreement("B", false, b.branchVersion))
            .change(WorkPatch(goal = "phase B"))
        val back = ContextHistory(a.original, switched.state)
        assertEquals(a.work, back.work)
        assertTrue(runCatching { back.editAgreement("replace", false, back.branchVersion) }.isFailure)
        assertTrue(runCatching { back.editAgreement("A", false, a.branchVersion) }.isFailure)
        val unlocked = ContextHistory(back.original, back.editAgreement("A", false, back.branchVersion))
        assertEquals("edited", unlocked.editAgreement("edited", true, unlocked.branchVersion).agreements.last().text)
        val edited = question.copy(parts = listOf(UIMessagePart.Text("now red")))
        assertNull(ContextHistory(listOf(edited, old), back.state).work.task.goal)
        val later = ContextHistory(back.original + UIMessage.user("brief aside"), back.state)
        assertEquals("phase A", later.work.task.goal)
        val closed = later.change(WorkPatch(endPhase = true))
        assertNull(closed.work.task.goal)
        assertTrue(closed.work.active.isEmpty())
        assertEquals("A", closed.work.agreement?.text)
        assertTrue(closed.state.checkpoints.isEmpty())
        val chat = Conversation(assistantId = Uuid.random(), messageNodes = closed.original.map { it.toMessageNode() },
            contextState = closed.state)
        val fork = checkNotNull(chat.fork(old.id, emptySet()) { it })
        assertEquals(a.work, ContextHistory(fork).work)
        assertEquals(1, fork.contextState.work.size)
        val regeneration = ContextHistory(ContextHistory.recallBranch(chat, chat.messageNodes[1].id, null), chat.contextState)
        assertNull(regeneration.work.prompt())
    }

    @Test
    fun `recent read promotes the original not the copy and active refs are soft but pins are hard`() = runTest {
        val recall = UIMessagePart.Tool("r", "conversation_history", "{}", listOf(UIMessagePart.Text(
            """{"action":"read","ref":"$ref","content":"page"}""")), stepIndex = 2, executionScope = "scope", finishedAt = Clock.System.now())
        val reply = UIMessage.assistant("").copy(parts = listOf(recall), committedPartCount = 1)
        val history = ContextHistory(initial.original + reply, initial.state)
        fun plan(h: ContextHistory) = ProtectionWindow(h, RequestBudget(500, 2000, 0, Long.MAX_VALUE))
        val unit = history.units(old.id).single()
        assertEquals(MaterialUse.ACTIVE, plan(history).material(unit))
        assertEquals(MaterialUse.HISTORICAL, plan(history).material(history.units(reply.id).single()))
        assertTrue(history.manualTrim(null, 0).state.trimmed.isEmpty())
        val ended = history.change(WorkPatch(endPhase = true))
        assertEquals(MaterialUse.HISTORICAL, plan(ended).material(unit))
        assertEquals(old.id, ended.manualTrim(null, 0).state.trimmed.single().messageId)
        val active = ended.change(WorkPatch(activate = ref))
        assertFalse(plan(active).permitsTrim(unit))
        assertTrue(plan(active).permitsTrim(unit, relax = true))
        val pinned = active.applyCommand(ContextCommand(old.id, active.statusFor(old.id)!!.version, ContextAction.PIN_TOOL, 0), null)
        val released = pinned.change(WorkPatch(release = ref))
        assertTrue(released.work.active.isEmpty())
        assertFalse(plan(released).permitsTrim(released.units(old.id).single(), relax = true))

        // The second investigation uses the exact same original. Ending notes may remove a
        // preference, never a user pin. Check the projected payload, not just the mark.
        val closed = pinned.change(WorkPatch(endPhase = true))
        assertTrue(closed.work.active.isEmpty())
        suspend fun outbound(input: ContextHistory): UIMessagePart.Tool {
            val local = input.manualTrim(null, 0)
            assertEquals(history.original, local.original)
            val step = StepRequest(ContextProjection(local).render().requestHistory(), TextGenerationParams(Model()))
            return step.measure(null).step.messages.single { it.id == old.id }.getTools().single()
        }
        assertEquals(tool.output, outbound(active).output)
        assertEquals(tool.output, outbound(closed).output)
        assertTrue(outbound(ended).output != tool.output)
        assertEquals(ref, historyRef(old.id, closed.original.single { it.id == old.id }.getTools().single()))
    }

    @Test fun `direct and last_user respect real provenance even for identical text and copied answers`() = runTest {
        val value = "Keep all raw files"
        val personal = UIMessage.user(value)
        val delegated = personal.copy(id = Uuid.random(), parts = personal.parts.markDebugSource())
        val authored = personal.copy(id = Uuid.random(), originalSite = OriginalSite(Uuid.random(), null, origin = UserOrigin.AUTHORED))
        val runtime = personal.copy(id = Uuid.random(), originalSite = OriginalSite(Uuid.random(), null, origin = UserOrigin.RUNTIME))
        val quoted = UIMessage.assistant("").copy(originalSite = OriginalSite(Uuid.random(), null), parts = listOf(
            UIMessagePart.Tool("ask", "ask_user", "{}", retired = true, approvalState = ToolApprovalState.Answered(value)),
        ))
        suspend fun stage(prefix: List<UIMessage>, source: String, basis: String? = null): Boolean {
            val extra = basis?.let { ", \"basis\":\"$it\"" } ?: ""
            val call = UIMessagePart.Tool("note", SESSION_STATE,
                """{"action":"decide","confirmed":"$value","scope":"for this review","source":"$source"$extra}""",
                startedAt = Clock.System.now(), outcomeUnknown = true, executionScope = "bound")
            val reply = old.copy(parts = listOf(call))
            val host = SessionStateTool()
            val h = ContextHistory(prefix + reply, initial.state)
            val staged = runCatching { host.definition("bound") { h to reply.id }.execute(call.inputAsJson()) }.isSuccess
            assertEquals(staged, host.awaitingResult)
            assertTrue(h.work.decisions.isEmpty())
            return staged
        }
        val work = listOf(UserOrigin.ASSIGNMENT, UserOrigin.REPORT).map { origin ->
            personal.copy(id = Uuid.random(), originalSite = OriginalSite(Uuid.random(), null, origin = origin))
        }
        for (row in listOf(authored, delegated, runtime) + work) {
            for (ref in listOf(row.bodyRef(), "last_user")) assertFalse(stage(listOf(personal, row), ref))
        }
        assertFalse(stage(listOf(quoted), partRef(quoted.id, 0)))
        val answerCall = quoted.getTools().single().copy(
            input = """{"questions":[{"id":"q","question":"Keep all raw files?"}]}""",
            approvalState = ToolApprovalState.Answered("Yes"),
        )
        val answered = quoted.copy(originalSite = null, parts = listOf(answerCall))
        assertTrue(stage(listOf(answered), partRef(answered.id, 0)))
        val noAnswer = answered.copy(parts = listOf(answerCall.copy(approvalState = ToolApprovalState.Approved)))
        assertFalse(stage(listOf(noAnswer), partRef(noAnswer.id, 0)))
        assertFalse(stage(listOf(UIMessage.assistant(value)), "last_user"))
        for (ref in listOf("last_user", personal.bodyRef())) assertTrue(stage(listOf(personal), ref))
        val answer = UIMessage.user("对，是 B")
        val definition = UIMessage.assistant("B: Keep all raw files")
        assertFalse(stage(listOf(answer), "last_user"))
        assertFalse(stage(listOf(answer, definition), answer.bodyRef(), definition.bodyRef()))
        assertTrue(stage(listOf(definition, answer), "last_user", definition.bodyRef()))
    }

    @Test fun `only changed committed progress resets exploration and the mixed result always follows it`() {
        val note = tool.copy(toolName = SESSION_STATE, toolCallId = "note", stepIndex = 2)
        val poll = tool.copy(toolName = "workspace_shell_output", toolCallId = "poll", stepIndex = 3,
            output = listOf(UIMessagePart.Text("""{"status":"running","output":""}""")))
        fun read(n: Int) = tool.copy(toolCallId = "read$n", stepIndex = n)
        for (mixed in listOf(listOf(note, read(2)), listOf(read(2), note))) {
            val parts = listOf(read(1)) + mixed + poll + (4..8).map(::read)
            val raw = ContextHistory(listOf(question, old.copy(parts = parts, committedPartCount = parts.size)), initial.state)
            val count = parts.indexOf(note) + 1
            val change = WorkChange(raw.ids, count, checkNotNull(raw.workSources.version(count)), WorkPatch(open = "verify A"))
            assertFalse(raw.facts.remindProgress) // Seven batches and only a receipt, not a committed note.
            val h = raw.copy(state = raw.state.copy(work = listOf(change)))
            assertTrue(h.facts.remindProgress)
            assertTrue(h.change(WorkPatch(open = "verify A")).facts.remindProgress)
            assertTrue(h.change(WorkPatch(activate = ref)).facts.remindProgress)
            assertTrue(h.change(WorkPatch(confirmed = "blue", source = question.bodyRef())).facts.remindProgress)
            assertFalse(h.change(WorkPatch(open = "verify B")).facts.remindProgress)
            assertFalse(h.change(WorkPatch(endPhase = true)).facts.remindProgress)
            assertFalse(h.copy(original = h.original + UIMessage.user("unrelated")).facts.remindProgress)
            assertFalse(h.copy(original = listOf(question, old)).facts.remindProgress)
        }
    }

    @Test fun `a runtime notice at the exploration boundary neither starts a turn nor cancels the prompt`() {
        val reads = (1..6).map { tool.copy(toolCallId = "read$it", stepIndex = it) }
        val tail = old.copy(parts = reads, committedPartCount = reads.size)
        val notice = UIMessage.user("").copy(parts = listOf(UIMessagePart.Notice("task", "finished")),
            originalSite = OriginalSite(tail.id, question.id, origin = UserOrigin.RUNTIME))
        val h = ContextHistory(listOf(question, tail, notice), initial.state)
        assertTrue(h.facts.remindProgress)
        assertFalse(h.copy(original = h.original + UIMessage.user("new task")).facts.remindProgress)
        assertFalse(h.copy(original = listOf(question, tail, notice.copy(originalSite = null))).facts.remindProgress)
        assertFalse(h.copy(original = h.original + UIMessage.assistant("done")).facts.remindProgress)
    }

    @Test fun `progress hint comes and goes without losing calibrated input or counting it as exploration growth`() = runTest {
        val provider = ProviderSetting.OpenAI()
        val model = Model(contextLength = 128_000)
        val params = TextGenerationParams(model, tools = listOf(SessionStateTool().definition("scope") { error("never") }))
        val manager = ContextManager(provider, meter = AppRequestMeter) { _, _ -> error("no summary") }
        val window = MainInputWindow()
        val scope = SampleScope("route", listOf(question.id), emptySet(), null)
        val state = initial.state.copy(policy = initial.state.policy.copy(enabled = false))
        var previous: InputObservation? = null
        var lastPlain: RequestBudget? = null
        for (n in 4..7) {
            val reads = (1..n).map { tool.copy(toolCallId = "read$it", stepIndex = it) }
            val h = ContextHistory(listOf(question, old.copy(parts = reads, committedPartCount = n)), state)
            val next = manager.prepare(h, { throw it }, previous) {
                StepRequest(it.render().requestHistory(), params).measure(provider, trackPrefix = true, meter = AppRequestMeter)
            }
            val budget = next.budget
            assertEquals(n == 6, next.request.messages.any { PROGRESS_HINT in it.toText() })
            assertEquals(n == 6, budget.localTokens > next.baseline.localTokens)
            val cmp = window.compare(scope, next.baseline, budget, null, n.toLong())
            if (n >= 6) {
                assertEquals(previous!!.reported, budget.reportedBase)
                assertEquals(budget.localTokens + 500, budget.inputTokens)
                assertTrue(budget.trend.warm)
                assertEquals(next.baseline.localTokens - lastPlain!!.localTokens, cmp.growth)
                assertEquals(cmp.growth, budget.trend.growth)
                assertTrue(checkNotNull(cmp.selected.reuse.common) > 4000)
                if (n == 7) assertTrue(checkNotNull(cmp.selected.reuse.common) < previous.prefix.order.last().through)
            }
            val report = TokenUsage(budget.localTokens + 500, 10, cachedTokens = budget.localTokens)
            window.complete(scope, null, budget, cmp, report, true, n.toLong())
            previous = budget.observation(report)
            lastPlain = next.baseline
        }
    }

    @Test fun `a later decision keeps the earlier snapshot in place and expires independently`() = runTest {
        val provider = ProviderSetting.OpenAI()
        val params = TextGenerationParams(Model(contextLength = 128_000))
        fun decide(q: UIMessage, text: String) = WorkDecision(Uuid.random().toString(), WorkDecision.Status.ACTIVE,
            null, text, "this task", q.bodyRef())
        val first = decide(question, "use blue")
        val second = decide(initial.original.last(), "start")
        val h = initial.copy(original = initial.original.take(2)).change(WorkPatch(decision = first))
        val later = UIMessage.assistant("x".repeat(60_000))
        // Nothing may be inserted after a bare assistant prefill. The second receipt
        // belongs to the next response, not to the 15K history interval being compared.
        val answer = UIMessage.assistant("").copy(parts = listOf(tool.copy(
            toolName = SESSION_STATE, toolCallId = "note2", stepIndex = 2)), committedPartCount = 1)
        val history = h.copy(original = initial.original + later)
        assertEquals(later, ContextProjection(history.change(WorkPatch(decision = second))).render().last())
        val before = history.copy(original = history.original + UIMessage.user("keep going") + answer)
        val after = before.change(WorkPatch(decision = second))
        suspend fun prefix(source: ContextHistory) = checkNotNull(StepRequest(ContextProjection(source).render(), params)
            .measure(provider, trackPrefix = true, meter = AppRequestMeter).budget.prefix)
        val prior = prefix(before)
        assertEquals(prior.order.last().through, prefix(after).commonTokens(prior))
        val expired = after.change(WorkPatch(decision = WorkDecision(Uuid.random().toString(),
            WorkDecision.Status.EXPIRED, second.id, "done")))
        assertEquals(ContextProjection(before).render(), ContextProjection(expired).render())
    }

    @Test fun `revocation requires a personal correction after the decision not its original evidence`() = runTest {
        val decision = WorkDecision(Uuid.random().toString(), WorkDecision.Status.ACTIVE, null, "use blue", "theme", question.bodyRef())
        val prior = initial.copy(original = initial.original.take(2)).change(WorkPatch(decision = decision))
        suspend fun stage(source: String): Boolean {
            val revoke = UIMessagePart.Tool("note", SESSION_STATE,
                """{"action":"revoke","target":"${decision.id}","source":"$source","reason":"obsolete"}""",
                startedAt = Clock.System.now(), outcomeUnknown = true, executionScope = "bound")
            val row = UIMessage.assistant("").copy(parts = listOf(revoke), committedPartCount = 1)
            val h = prior.copy(original = prior.original + UIMessage.user("no more blue") + row)
            val host = SessionStateTool()
            val staged = runCatching { host.definition("bound") { h to row.id }.execute(revoke.inputAsJson()) }.isSuccess
            assertEquals(staged, host.awaitingResult)
            return staged
        }
        assertTrue(stage("last_user"))
        assertFalse(stage(question.bodyRef()))
    }

    @Test fun `hint is optional even when management is off and never forces a rewrite or a retry`() = runTest {
        val reads = (1..6).map { tool.copy(toolCallId = "read$it", stepIndex = it) }
        val input = listOf(question, old.copy(parts = reads, committedPartCount = reads.size))
        suspend fun prepare(limit: Int, enabled: Boolean, capable: Boolean, rejected: Boolean = false): PreparedContext {
            val h = ContextHistory(input, ConversationContext(policy = ConversationContextPolicy(
                enabled = enabled, strictInputTokens = limit)))
            val manager = ContextManager(null) { _, _ -> error("unexpected paid work") }
            val tools = if (!capable) emptyList() else listOf(SessionStateTool().definition("scope") { error("not called") })
            var compiled = 0
            return manager.prepare(h, { throw it }, rejected = rejected) { projection ->
                compiled++
                StepRequest(projection.render().requestHistory(), TextGenerationParams(Model(), tools = tools)).measure(null)
            }.also { assertEquals(1, compiled) }
        }
        for (enabled in listOf(false, true)) {
            val loose = prepare(128_000, enabled, true)
            assertTrue(PROGRESS_HINT in loose.request.messages.last().toText())
            assertTrue(loose.budget.localTokens > loose.baseline.localTokens)
            assertTrue(loose.budget.bodyBytes > loose.baseline.bodyBytes)
            val tail = loose.request.messages.last().toText()
            assertEquals(reads.takeLast(3).reversed().map { historyRef(old.id, it) },
                tail.lines().drop(2).map { it.substringAfterLast(' ') })
            val plainLimit = loose.baseline.inputTokens + 50
            val plain = prepare(plainLimit, enabled, true)
            assertEquals(PROGRESS_HINT, plain.request.messages.single { it.isSynthetic }.toText())
            assertEquals(loose.state.copy(policy = loose.state.policy.copy(strictInputTokens = plainLimit)), plain.state)
            assertTrue(plain.budget.inputTokens <= plainLimit && plain.budget.inputTokens < loose.budget.inputTokens)
            val tight = prepare(loose.baseline.inputTokens + 1, enabled, true)
            assertEquals(loose.baseline.localTokens, tight.budget.localTokens)
            assertFalse(PROGRESS_HINT in tight.request.messages.toString())
            assertTrue(tight.state.trimmed.isEmpty() && tight.state.checkpoints.isEmpty())
            assertFalse(PROGRESS_HINT in prepare(128_000, enabled, false).request.messages.toString())
        }
        assertFalse(PROGRESS_HINT in prepare(128_000, false, true, rejected = true).request.messages.toString())
    }

    @Test fun `recent refs exclude held processed hidden and ambiguous results and never copy tool data`() {
        fun read(n: Int) = tool.copy(toolName = "workspace_shell", toolCallId = "call$n", stepIndex = n,
            input = """{"command":"PRIVATE-COMMAND"}""", output = listOf(UIMessagePart.Text("PRIVATE-CONTENT")))
        val duplicate = read(5)
        val parts = (1..4).map(::read) + listOf(duplicate, duplicate, read(6),
            read(6).copy(toolCallId = "receipt", toolName = "conversation_history"),
            read(6).copy(toolCallId = "bad", toolName = "bad\nPRIVATE-NAME"))
        val row = old.copy(parts = parts, committedPartCount = parts.size)
        val h = ContextHistory(listOf(question, row), initial.state)
        val hint = h.facts.progressHint()
        assertTrue(h.facts.remindProgress)
        assertFalse("PRIVATE" in hint)
        val refs = listOf(8, 6, 3).map { row.historyRef(it) }
        assertEquals(refs, hint.lines().drop(2).map { it.substringAfterLast(' ') })
        assertTrue("6.1 workspace_shell" in hint)
        val held = h.change(WorkPatch(activate = refs.first(), processed = listOf(refs[1])))
        val saved = held.state.copy(trimmed = setOf(me.rerere.rikkahub.data.model.TrimmedOutput(
            old.id, "call4", 3, 100L, row.blockVersion(3))))
        assertEquals(PROGRESS_HINT, held.copy(state = saved).facts.progressHint())

        val revoked = read(6).copy(toolName = "conversation_search")
        val blocked = row.copy(parts = (1..5).map(::read) + revoked, committedPartCount = 6)
        val limited = ContextHistory(listOf(question, blocked), initial.state).forAccess(me.rerere.rikkahub.data.ai.DataAccess())
        assertFalse(blocked.historyRef(5) in limited.facts.progressHint())
        assertFalse(limited.facts.remindProgress)
    }

    @Test fun `new result references get one measured lookup hint even above preference but never require it`() = runTest {
        val big = tool.copy(output = listOf(UIMessagePart.Text("prior evidence ".repeat(4000))))
        val reads = listOf(big) + (2..6).map { i ->
            tool.copy(toolCallId = "r$i", stepIndex = i, output = listOf(UIMessagePart.Text("done $i")))
        }
        val input = listOf(question, old.copy(parts = reads, committedPartCount = reads.size))
        val state = initial.state.copy(policy = initial.state.policy.copy(triggerTokens = 6000, allowHandoff = false))
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(temp.root), Uuid.random()) { input }
        val lookup = createConversationHistoryTool(reader)
        val notes = SessionStateTool().definition("scope") { error("not invoked") }
        val manager = ContextManager(null) { _, _ -> error("no summary") }
        suspend fun prepare(
            context: ConversationContext = state, capable: Boolean = true, rejected: Boolean = false,
        ): PreparedContext {
            val tools = if (capable) listOf(lookup, notes) else listOf(notes)
            val params = TextGenerationParams(Model(contextLength = 128_000), tools = tools)
            return manager.prepare(ContextHistory(input, context), { throw it }, rejected = rejected) {
                StepRequest(it.render().requestHistory(), params).measure(null)
            }
        }
        val first = prepare()
        val record = checkNotNull(first.record)
        assertTrue(first.baseline.inputTokens > state.policy.triggerTokens)
        assertTrue(record.trimmed > 0)
        assertTrue(first.budget.localTokens > record.after)
        assertTrue(first.budget.inputTokens <= state.policy.triggerTokens)
        val messages = first.request.messages
        assertEquals(HISTORY_HINT, messages.single { it.isSynthetic }.toText())
        val marker = historyRef(old.id, big)
        assertTrue(messages.any { marker in it.toText() || it.getTools().any { call -> marker in call.output.toString() } })
        assertTrue("prior evidence" in reader.read(marker, limit = 256).content)
        assertFalse(HISTORY_HINT in prepare(first.state).request.messages.toString())
        assertFalse(HISTORY_HINT in prepare(capable = false).request.messages.toString())
        assertFalse(HISTORY_HINT in prepare(rejected = true).request.messages.toString())

        // A hard limit with space for just the local result must not cause a second cut.
        val tight = prepare(state.copy(policy = state.policy.copy(strictInputTokens = record.after + 1)))
        assertEquals(first.state.trimmed, tight.state.trimmed)
        assertEquals(record.after, tight.budget.localTokens)
        assertFalse(tight.request.messages.any { it.isSynthetic })
    }

    @Test fun `new chat working set is adaptive but old missing preference remains eight`() {
        val role = Assistant()
        val state = Settings(assistants = listOf(role)).newConversation(Uuid.random(), role.id, null).contextState
        assertEquals(0, storedContext(JsonInstant.encodeToString(state)).policy.keepRecentAgentSteps)
        assertEquals(8, storedContext("{}").policy.keepRecentAgentSteps)
        val reads = (1..8).map { tool.copy(toolCallId = "read$it", stepIndex = it) }
        val huge = reads.last().copy(output = listOf(UIMessagePart.Text("large".repeat(30000))))
        val h = ContextHistory(listOf(question, old.copy(parts = reads.dropLast(1) + huge, committedPartCount = 8)), state)
        assertTrue(h.facts.recent.size in 2..7)
        assertTrue(h.facts.timeline.takeLast(2).all { it in h.facts.recent })
        val normal = RequestBudget(10000, 100000, 0, 100)
        val peak = normal.copy(trend = InputTrend(growth = 40000))
        val active = h.change(WorkPatch(activate = historyRef(old.id, reads.first())))
        assertTrue(ProtectionWindow(active, normal).soft(h.facts.timeline.first()))
        assertEquals(ProtectionWindow(h, normal).recentBudget, ProtectionWindow(h, peak).recentBudget)
    }

    @Test fun `processed advice competes only after analysis and never against a hold dependency or version change`() = runTest {
        val raw = initial.copy(state = initial.state.copy(policy = ConversationContextPolicy(
            keepRecentAgentSteps = 0, triggerTokens = 1200, allowHandoff = false)))
        val tail = UIMessage.assistant("").copy(parts = listOf(tool.copy(toolCallId = "next", output = listOf(
            UIMessagePart.Text("done")), stepIndex = 2)), committedPartCount = 1)
        val source = raw.copy(original = raw.original + tail)
        val patch = WorkPatch(processed = listOf(ref))
        val marked = source.change(patch)
        assertTrue(marked.work.active.isEmpty())
        assertTrue(marked.change(WorkPatch(endPhase = true)).work.processed.isEmpty())
        val manager = ContextManager(null) { _, _ -> error("not authorized") }
        suspend fun prepare(h: ContextHistory) = manager.prepare(h, { throw it }) {
            StepRequest(it.render().requestHistory(), TextGenerationParams(Model(contextLength = 128000))).measure(null)
        }
        assertTrue(prepare(source).state.trimmed.isEmpty())
        assertTrue(prepare(raw.change(patch)).state.trimmed.isEmpty())
        assertEquals(old.id, prepare(marked).state.trimmed.single().messageId)
        assertNull(marked.work.prompt())
        assertNull(marked.work.progressAt)
        val explicit = marked.copy(state = marked.state.copy(policy = marked.state.policy.copy(keepRecentAgentSteps = 8)))
        assertTrue(prepare(explicit).state.trimmed.isEmpty())
        val off = marked.copy(state = marked.state.copy(policy = marked.state.policy.copy(enabled = false)))
        assertEquals(prepare(off).request.messages, prepare(source).request.messages)
        val partial = UIMessagePart.Tool("r", "conversation_history", "{}", listOf(UIMessagePart.Text(
            """{"action":"read","ref":"$ref","content":"one line"}""")), stepIndex = 3,
            executionScope = "bound", finishedAt = Clock.System.now())
        val lookup = marked.copy(original = marked.original + UIMessage.assistant("").copy(parts = listOf(partial), committedPartCount = 1))
        val readFact = lookup.facts.fact(lookup.units(old.id).single())
        assertTrue(UseSignal.RECALLED in readFact.signals)
        assertFalse(UseSignal.PROCESSED in readFact.signals)
        assertTrue(prepare(lookup).state.trimmed.isEmpty())
        val activated = marked.change(WorkPatch(activate = ref))
        assertTrue(activated.work.processed.isEmpty())
        assertTrue(prepare(activated.change(WorkPatch(release = ref))).state.trimmed.isEmpty())
        assertTrue(prepare(source.change(WorkPatch(release = ref))).state.trimmed.isEmpty())
        val pin = marked.applyCommand(ContextCommand(old.id, marked.statusFor(old.id)!!.version, ContextAction.PIN_TOOL, 0), null)
        assertTrue(prepare(pin).state.trimmed.isEmpty())
        val changed = marked.copy(original = listOf(question, old.copy(parts = listOf(tool.copy(input = "changed")))) + marked.original.drop(2))
        assertTrue(changed.work.processed.isEmpty())
        assertTrue(prepare(changed).state.trimmed.isEmpty())
        val alternate = marked.copy(original = listOf(question, old.copy(id = Uuid.random())) + marked.original.drop(2))
        assertTrue(alternate.work.processed.isEmpty())
        val hidden = marked.copy(state = marked.state.copy(excludedMessages = setOf(old.id)))
        assertTrue(hidden.work.processed.isEmpty())
        assertFalse(old in prepare(hidden).request.messages)
    }

    @Test fun `control receipts do not veto a processed log but the complete protocol group still locks together`() = runTest {
        val next = tool.copy(toolCallId = "next", stepIndex = 2, output = listOf(UIMessagePart.Text("done")))
        for (name in listOf(SESSION_STATE, "conversation_history", "request_compaction")) {
            val receipt = tool.copy(toolCallId = "note", toolName = name, output = listOf(UIMessagePart.Text("{}")))
            fun history(sibling: UIMessagePart.Tool, keep: Int = 0): ContextHistory {
                val parts = listOf(tool, sibling, next)
                val row = old.copy(parts = parts, committedPartCount = parts.size)
                val state = ConversationContext(policy = ConversationContextPolicy(triggerTokens = 1200, keepRecentAgentSteps = keep, allowHandoff = false))
                return ContextHistory(listOf(question, row), state).change(WorkPatch(processed = listOf(ref)))
            }
            suspend fun run(h: ContextHistory) = ContextManager(null) { _, _ -> error("no summary") }
                .prepare(h, { throw it }) {
                    StepRequest(it.render().requestHistory(), TextGenerationParams(Model(contextLength = 128000))).measure(null)
                }
            val h = history(receipt)
            val chosen = run(h)
            assertEquals("read", chosen.state.trimmed.single().toolCallId)
            assertTrue(chosen.request.messages.flatMap { it.getTools() }.any { it.toolCallId == "note" })
            assertTrue(run(history(receipt, 8)).state.trimmed.isEmpty())
            assertTrue(run(history(receipt.copy(outcomeUnknown = true))).state.trimmed.isEmpty())
            assertTrue(run(history(receipt.copy(toolName = "ordinary"))).state.trimmed.isEmpty())
        }
    }

    @Test fun `processed results can release retained arguments without changing an earlier manual owner`() = runTest {
        val big = tool.copy(toolName = "workspace_shell", input = "script".repeat(3500))
        val logs = old.copy(parts = listOf(big))
        val tail = UIMessage.assistant("").copy(parts = listOf(tool.copy(toolCallId = "tail", stepIndex = 2)), committedPartCount = 1)
        val h = ContextHistory(listOf(question, logs, UIMessage.user("continue"), tail), initial.state.copy(
            policy = ConversationContextPolicy(triggerTokens = 1200, keepRecentAgentSteps = 0, allowHandoff = false)))
        val resultOnly = h.trimmed(h.trimCandidates(null).filter { it.messageId == logs.id }.map { it.copy(foldCall = false) }, manual = true)
        val marked = resultOnly.change(WorkPatch(processed = listOf(historyRef(old.id, big))))
        suspend fun run(source: ContextHistory) = ContextManager(null) { _, _ -> error("no summary") }
            .prepare(source, { throw it }) {
                StepRequest(it.render().requestHistory(), TextGenerationParams(Model(contextLength = 128000))).measure(null)
            }
        val before = run(resultOnly)
        assertFalse(before.state.trimmed.single().foldCall)
        val cleaned = run(marked)
        assertTrue(cleaned.budget.localTokens < before.budget.localTokens - 4000)
        val saved = cleaned.state.trimmed.single()
        assertTrue(saved.foldCall)
        assertEquals(true, saved.resultChoice?.manual)
    }

    @Test fun `a processed batch is all or nothing and cannot rely on a missing archive`() = runTest {
        val id = Uuid.random()
        val archives = ToolOutputStore.inDirectory(temp.root)
        val stored = archives.write(id, "original output")
        val archive = tool.copy(output = listOf(UIMessagePart.Text("preview", stored.metadata)))
        suspend fun accepted(part: UIMessagePart.Tool = archive, refs: String = "call:read"): Boolean {
            val host = SessionStateTool()
            val mark = UIMessagePart.Tool("mark", SESSION_STATE, """{"action":"processed","ref":"$refs"}""",
                startedAt = Clock.System.now(), outcomeUnknown = true, executionScope = "bound")
            val row = UIMessage.assistant("").copy(parts = listOf(mark), committedPartCount = 1)
            val h = ContextHistory(listOf(question, old.copy(parts = listOf(part)), UIMessage.user("next"), row), initial.state)
            val definition = host.definition("bound", verifyArchive = { key, bytes ->
                archives.withArchive(id, key, bytes) { Unit }
            }) { h to row.id }
            val success = runCatching { definition.execute(mark.inputAsJson()) }.isSuccess
            assertEquals(success, host.awaitingResult)
            assertTrue(h.work.processed.isEmpty())
            return success
        }
        assertTrue(accepted())
        assertFalse(accepted(refs = "call:read,call:missing"))
        assertFalse(accepted(refs = question.bodyRef()))
        assertFalse(accepted(archive.copy(outcomeUnknown = true)))
        archives.deleteConversation(id)
        assertFalse(accepted())
        assertTrue(accepted(tool))
    }

    @Test fun `batched processed advice on search wrong file and build log changes only eligible complete projections`() = runTest {
        val first = listOf("workspace_search", "workspace_read_file", "workspace_shell").mapIndexed { i, name ->
            tool.copy(toolName = name, toolCallId = "result-$i", output = listOf(UIMessagePart.Text("evidence-$i".repeat(500))))
        }
        val later = tool.copy(toolCallId = "new", stepIndex = 2, output = listOf(UIMessagePart.Text("continue")))
        val results = old.copy(parts = first + later, committedPartCount = 4)
        val source = ContextHistory(listOf(question, results), initial.state.copy(policy =
            ConversationContextPolicy(keepRecentAgentSteps = 0, triggerTokens = 3000, allowHandoff = false)))
        val refs = first.map { historyRef(old.id, it) }
        val marked = source.change(WorkPatch(processed = refs))
        val partial = source.change(WorkPatch(processed = refs.take(2)))
        val active = marked.change(WorkPatch(activate = refs.last()))
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(temp.root), Uuid.random()) { marked.modelBranch }
        val model = Model(contextLength = 128000)
        val scope = SampleScope("route", source.ids, emptySet(), InputPreference(3000))
        val manager = ContextManager(null) { _, _ -> error("not authorized") }
        for (rates in listOf(null, RequestRates(0.05, 1.25, tier = LongInputTier(3000, 2.0, TierMode.WHOLE)))) {
            val outlook = MainInputWindow().outlook(scope, rates, 1L)
            suspend fun run(h: ContextHistory, events: MutableList<ResearchEvent>? = null) = manager.prepare(
                h, { throw it }, outlook = outlook, research = events?.let { rows ->
                    ContextResearch({ true }, { rows += it }, { error("unexpected observation failure") })
                },
            ) { StepRequest(it.render().requestHistory(), TextGenerationParams(model)).measure(null) }
            val untouched = run(source)
            assertEquals(untouched.request.messages, run(partial).request.messages)
            assertTrue(run(active).state.trimmed.isEmpty())
            val events = mutableListOf<ResearchEvent>()
            val result = run(marked, events)
            assertEquals(result.request.messages, run(marked).request.messages)
            assertEquals(3, result.state.trimmed.size)
            assertEquals(3, events.filterIsInstance<ResearchEvent.Processed>().count { it.status == MarkStatus.SELECTED })
            val path = events.filterIsInstance<ResearchEvent.Path>().single { it.selected }
            assertNull(path.reusable)
            assertNull(path.cost) // even a quote cannot establish the first cache hit
            assertTrue(result.budget.localTokens < untouched.budget.localTokens - 3000)
            // Tiny arguments can remain as protocol pairs. Check payload and retrieval, not call count.
            val projected = result.request.messages.last()
            assertEquals(later, projected.getTools().last())
            val content = projected.parts.filterIsInstance<UIMessagePart.Text>() +
                projected.getTools().flatMap { it.output }.filterIsInstance<UIMessagePart.Text>()
            for ((i, ref) in refs.withIndex()) {
                assertTrue(content.any { ref in it.text })
                assertFalse(content.any { "evidence-$i" in it.text })
                assertTrue("evidence-$i" in reader.read(ref, limit = 128).content)
            }
            val explicit = marked.copy(state = marked.state.copy(policy = marked.state.policy.copy(keepRecentAgentSteps = 8)))
            val held = mutableListOf<ResearchEvent>()
            assertTrue(run(explicit, held).state.trimmed.isEmpty())
            assertEquals(3, held.filterIsInstance<ResearchEvent.Processed>().count { it.status == MarkStatus.HELD })
        }
    }

    @Test fun `view after eight batches does not evict business evidence or create a handoff cut`() = runTest {
        val reads = (1..8).map { tool.copy(toolCallId = "r$it", stepIndex = it) }
        val view = UIMessagePart.Tool("note", SESSION_STATE, """{"action":"view"}""",
            listOf(UIMessagePart.Text("See current session snapshot.")), stepIndex = 9)
        fun after(parts: List<UIMessagePart.Tool>) = ContextHistory(listOf(question,
            old.copy(parts = parts, committedPartCount = parts.size)), ConversationContext(
                policy = ConversationContextPolicy(keepRecentAgentSteps = 8)))
        val onlyView = after(reads + view)
        val mixed = after(reads + view + tool.copy(toolCallId = "r9", stepIndex = 9))
        assertEquals((1..8).toList(), onlyView.facts.recent.map { it.step })
        assertTrue(ContextPlanner.completedPrefixes(onlyView).isEmpty())
        assertTrue(onlyView.manualTrim(null, 0).state.trimmed.isEmpty())
        assertEquals((2..9).toList(), mixed.facts.recent.map { it.step })
        assertEquals(1, ContextPlanner.completedPrefixes(mixed).single().throughParts)
        assertEquals(0, mixed.manualTrim(null, 0).state.trimmed.single().partIndex)
        assertEquals(9, ContextProjection(onlyView).render().last().getTools().size)

        // Repeat on the production shape: one immutable response per batch, one answer cursor.
        fun original(parts: List<UIMessagePart.Tool>): ContextHistory {
            val time = ContextBaselineWorkloads.fixedInstant
            val answer = ContextBaselineWorkloads.assistantMessage(77, parts.map {
                it.copy(startedAt = time, finishedAt = time, executionScope = "scope")
            }, stepCount = 9)
            return originalWorkload(listOf(question, answer), onlyView.state)
        }
        val viewRows = original(reads + view)
        assertTrue(ContextPlanner.completedPrefixes(viewRows).isEmpty())
        assertTrue(viewRows.manualTrim(null, 0).state.trimmed.isEmpty())
        val mixedRows = original(reads + view + tool.copy(toolCallId = "r9", stepIndex = 9))
        val first = mixedRows.branch[1].id
        assertEquals(first, ContextPlanner.completedPrefixes(mixedRows).single().replyId)
        assertEquals(first, mixedRows.manualTrim(null, 0).state.trimmed.single().messageId)
    }

    @Test fun reviewRetiredDecision() = runTest {
        val terms = "内部测试允许缓存，生产禁用，除非另有授权。拒绝外发，因为可能包含私有材料。".repeat(4)
        val opening = UIMessage.user(terms)
        val initial = ContextHistory(listOf(opening, UIMessage.assistant("noted")), ConversationContext())
        val decision = WorkDecision(Uuid.random().toString(), WorkDecision.Status.ACTIVE, null, terms, "testing", opening.bodyRef())
        val active = initial.change(WorkPatch(decision = decision)).change(WorkPatch(endPhase = true))
        val unrelated = UIMessage.user("investigate")
        val correction = UIMessage.user("所有环境全部禁用")
        val lookup = old.copy(parts = listOf(tool.copy(toolName = "conversation_read")))
        val rows = active.original + listOf(unrelated, lookup, correction, UIMessage.assistant("acknowledged"))
        val reference = active.copy(original = rows).decisionCopies.getValue(opening.id)
        for (status in WorkDecision.Status.entries.reversed()) {
            val revision = WorkDecision(Uuid.random().toString(), status, decision.id, correction.toText(), "testing", correction.bodyRef())
            val h = active.copy(original = rows, state = active.state.copy(decisionReferences = setOf(reference)))
                .change(WorkPatch(decision = revision))
            assertFalse(decision.id in h.work.decisions)
            val excluded = h.applyCommand(ContextCommand(unrelated.id, h.statusFor(unrelated.id)!!.version, ContextAction.EXCLUDE), null)
            val reopened = h.copy(state = JsonInstant.decodeFromString<ConversationContext>(JsonInstant.encodeToString(excluded.state)))
            val included = reopened.applyCommand(ContextCommand(unrelated.id, reopened.statusFor(unrelated.id)!!.version,
                ContextAction.INCLUDE), null)
            val denied = h.forAccess(me.rerere.rikkahub.data.ai.DataAccess())
            val originals = rows.associateBy { it.id }
            val fork = h.copy(state = h.state.copy(work = h.state.forkWork(originals, originals, me.rerere.rikkahub.data.ai.DataAccess())))
            val edited = h.copy(original = rows.map { if (it == unrelated) it.copy(parts = listOf(UIMessagePart.Text("edit"))) else it })
            for (snapshot in listOf(reopened, included, denied, fork, edited)) {
                val rendered = ContextProjection(snapshot).render().joinToString { it.toText() }
                assertFalse("Task decision ${decision.id}" in rendered || "User decision" in rendered)
                assertTrue(terms in rendered && correction.toText() in rendered)
                assertTrue(snapshot.work.decisions.isEmpty())
            }
            val alternative = h.copy(original = rows.dropLast(1) + UIMessage.assistant("other branch"))
            assertEquals(setOf(decision.id), alternative.work.decisions.keys)
            assertFalse(decision.id in alternative.copy(original = rows).work.decisions)
            if (status == WorkDecision.Status.ACTIVE) {
                val later = h.copy(original = rows + UIMessage.user("never") + UIMessage.assistant("ok"))
                    .change(WorkPatch(decision = revision.copy(id = Uuid.random().toString(), target = revision.id,
                        status = WorkDecision.Status.EXPIRED)))
                assertTrue(later.work.decisions.isEmpty())
                assertTrue(later.forAccess(me.rerere.rikkahub.data.ai.DataAccess()).work.decisions.isEmpty())
            }
        }
    }

    @Test fun reviewExternalDefinition() = runTest {
        val confirmation = "对，就是 B。执行范围按照上一页方案表中第二列的约定；请保留刚才讨论的那一项例外，否决另一方案的原因也按刚才说的，不用再写一遍。这里我只是确认最终选项，后面的所有阶段都按这一项办，实施前再核实边界，别混用另外那一套。"
        for (definition in listOf("B: internal only, except audit; reject upload", "B: production only, except staging; reject caching")) {
            val user = UIMessage.user(confirmation)
            val prefix = listOf(question, UIMessage.assistant(definition), user)
            val call = UIMessagePart.Tool("note", SESSION_STATE,
                """{"action":"decide","confirmed":"$confirmation","scope":"project","source":"last_user"}""",
                startedAt = Clock.System.now(), outcomeUnknown = true, executionScope = "bound")
            val row = old.copy(parts = listOf(call))
            val host = SessionStateTool()
            val raw = ContextHistory(prefix + row, initial.state)
            val accepted = runCatching { host.definition("bound") { raw to row.id }.execute(call.inputAsJson()) }.isSuccess
            // Even already persisted, formerly admitted notes must not certify equivalence.
            val note = WorkDecision(Uuid.random().toString(), WorkDecision.Status.ACTIVE, null, confirmation, "project", user.bodyRef())
            val saved = ContextHistory(prefix + UIMessage.assistant("noted"), initial.state)
                .change(WorkPatch(decision = note)).change(WorkPatch(endPhase = true))
            val h = saved.copy(original = saved.original + UIMessage.user("continue"))
            val hidden = h.compacted(2, "table reviewed")
            assertFalse(accepted)
            val excluded = h.applyCommand(ContextCommand(prefix[1].id, h.statusFor(prefix[1].id)!!.version, ContextAction.EXCLUDE), null)
            for (view in listOf(h, hidden, excluded)) {
                assertFalse(user.id in view.decisionCopies)
                val outgoing = ContextProjection(view).render()
                assertEquals(confirmation, outgoing.first { it.id == user.id }.toText())
                assertEquals(view === h, outgoing.any { definition in it.toText() })
            }
        }
    }

}
