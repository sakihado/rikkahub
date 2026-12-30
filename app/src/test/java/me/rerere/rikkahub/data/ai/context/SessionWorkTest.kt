package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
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
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.bodyRef
import me.rerere.rikkahub.data.ai.history.partRef
import me.rerere.rikkahub.data.ai.history.evidence
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.tools.SESSION_STATE
import me.rerere.rikkahub.data.ai.tools.SessionStateTool
import me.rerere.rikkahub.data.ai.tools.boundTo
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
        for (row in listOf(authored, delegated, runtime)) {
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

    @Test fun `hint is optional even when management is off and never forces a rewrite or a retry`() = runTest {
        val reads = (1..6).map { tool.copy(toolCallId = "read$it", stepIndex = it) }
        val input = listOf(question, old.copy(parts = reads, committedPartCount = reads.size))
        suspend fun prepare(limit: Int, enabled: Boolean, capable: Boolean, rejected: Boolean = false): PreparedContext {
            val h = ContextHistory(input, ConversationContext(policy = ConversationContextPolicy(
                enabled = enabled, strictInputTokens = limit)))
            val manager = ContextManager(null) { _, _ -> error("unexpected paid work") }
            val tools = if (!capable) emptyList() else listOf(SessionStateTool().definition("scope") { error("not called") })
            return manager.prepare(h, { throw it }, rejected = rejected) { projection ->
                val messages = projection.render()
                val cost = if (messages.any { PROGRESS_HINT in it.toText() }) 110 else 100
                PreparedModelRequest(StepRequest(messages, TextGenerationParams(Model(), tools = tools)),
                    RequestBudget(cost, 2000, 0, 10000))
            }
        }
        for (enabled in listOf(false, true)) {
            assertEquals(110, prepare(120, enabled, true).budget.localTokens)
            val tight = prepare(105, enabled, true)
            assertEquals(100, tight.budget.localTokens)
            assertFalse(PROGRESS_HINT in tight.request.messages.toString())
            assertTrue(tight.state.trimmed.isEmpty() && tight.state.checkpoints.isEmpty())
            assertEquals(100, prepare(120, enabled, false).budget.localTokens)
        }
        assertEquals(100, prepare(120, false, true, rejected = true).budget.localTokens)
    }

    @Test fun `new chat working set is adaptive but old missing preference remains eight`() {
        val role = Assistant()
        val state = Settings(assistants = listOf(role)).newConversation(Uuid.random(), role.id, null).contextState
        assertEquals(0, readContext(JsonInstant.encodeToString(state)).policy.keepRecentAgentSteps)
        assertEquals(8, readContext("{}").policy.keepRecentAgentSteps)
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
}
