package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.requestHistory
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compressionMessages
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.bodyRef
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.pendingMemoryTurns
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryTool
import me.rerere.rikkahub.data.model.ContextCheckpoint
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.CoveredMessage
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
import kotlin.uuid.Uuid

class StageHandoffTest {
    @get:Rule val temp = TemporaryFolder()
    private val state = ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 1))
    private val a = listOf(UIMessage.user("苹果：用青色，不要红色"), UIMessage.assistant("noted".repeat(220)))
    private val b = listOf(UIMessage.user("make a calendar"), UIMessage.assistant("first draft".repeat(120)))
    private val current = UIMessage.user("继续")
    private val messages = a + b + current
    private val aSummary = "[Context Handoff]\n## Goal\n苹果配色\n## Decisions\n青色已确认"
    private val bSummary = "Calendar\nDraft not verified"
    private fun ContextHistory.sent() = ContextProjection(this).render().joinToString { it.toText() }
    private fun ContextHistory.chat() = Conversation(assistantId = Uuid.random(), messageNodes = original.map { it.toMessageNode() },
        contextState = this.state)
    private fun ContextHistory.changed(index: Int, patch: WorkPatch): ContextHistory {
        val change = WorkChange(ids.take(index + 1), 1, checkNotNull(workSources.version(1, index + 1)), patch)
        return ContextHistory(branch, this.state.copy(work = this.state.work + change))
    }

    @Test fun sameReleaseAtDifferentPositions() = runTest {
        val model = ContextBaselineWorkloads.defaultModel()
        val route = ContextBaselineWorkloads.defaultResponsesProvider()
        val compile = ContextBaselineWorkloads.offlineCompiler(route, model)
            .preparation(route, TextGenerationParams(model), null, AppRequestMeter)
        val original = List(10) { index ->
            listOf(UIMessage.user("q$index"), UIMessage.assistant("$index" + "文".repeat(3000)))
        }.flatten() + current
        suspend fun cost(groups: List<List<Int>>): Pair<Int, Long> {
            val rows = original.toMutableList()
            suspend fun measure() = compile(ContextProjection(ContextHistory(rows.toList(), state))).budget
            val first = measure()
            var previous = first
            var extra = 0L
            for (group in groups) {
                for (i in group) rows[i] = rows[i].copy(parts = listOf(UIMessagePart.Text("ref")))
                val next = measure()
                extra += next.localTokens - checkNotNull(next.prefix!!.commonTokens(previous.prefix!!))
                previous = next
            }
            return first.localTokens - previous.localTokens to extra
        }
        val early = cost(listOf(listOf(1), listOf(3)))
        val merged = cost(listOf(listOf(1, 3)))
        val late = cost(listOf(listOf(17), listOf(19)))
        assertEquals(early.first, merged.first)
        assertEquals(early.first, late.first)
        assertTrue(early.second > merged.second && merged.second > late.second)
        println("C09 same release: early=$early merged=$merged late=$late")
    }

    @Test fun progressAndReadExcerptLeaveStableFrontAlone() = runTest {
        val model = ContextBaselineWorkloads.defaultModel()
        val route = ContextBaselineWorkloads.defaultResponsesProvider()
        val compile = ContextBaselineWorkloads.offlineCompiler(route, model)
            .preparation(route, TextGenerationParams(model), null, AppRequestMeter)
        val stable = UIMessage.assistant("保".repeat(6000))
        val ref = stable.bodyRef()
        val reply = UIMessage.assistant("")
        suspend fun prepare(progress: String, excerpt: String): InputPrefix {
            val call = UIMessagePart.Tool("lookup", "conversation_history", """{"action":"read","ref":"$ref"}""",
                output = listOf(UIMessagePart.Text("""{"action":"read","ref":"$ref","content":"$excerpt"}""")), stepIndex = 1)
            val tail = reply.copy(parts = listOf(call), committedPartCount = 1)
            val history = ContextHistory(listOf(a[0], stable, current, tail), state).changed(3, WorkPatch(progress = progress))
            val request = compile(ContextProjection(history))
            val wire = ContextBaselineWorkloads.captureWireBody(route, request.step)
            assertTrue(progress in wire && excerpt in wire && ref in wire && current.toText() in wire)
            return checkNotNull(request.budget.prefix)
        }
        val base = prepare("progress-1", "excerpt-1")
        for (changed in listOf(prepare("progress-2", "excerpt-1"), prepare("progress-1", "excerpt-2"))) {
            assertTrue(checkNotNull(base.commonTokens(changed)) >= 6000)
        }
    }

    @Test fun switchingStageKeepsTheSharedPrefix() = runTest {
        val middle = listOf(UIMessage.user("intervening task"), UIMessage.assistant("保".repeat(6000)))
        val both = ContextHistory(a + b + middle + current, state).compacted(2, aSummary).compacted(2, bSummary)
        val model = ContextBaselineWorkloads.defaultModel()
        val route = ContextBaselineWorkloads.defaultResponsesProvider()
        val compile = ContextBaselineWorkloads.offlineCompiler(route, model)
            .preparation(route, TextGenerationParams(model), null, AppRequestMeter)
        suspend fun choose(index: Int): PreparedModelRequest {
            val focus = both.stages[index]
            val question = current.copy(parts = listOf(UIMessagePart.Text("continue ${focus.stageRef}")))
            val h = both.copy(original = both.original.dropLast(1) + question)
            val compiled = ContextProjection(h).render().requestHistory()
            assertEquals(question, compiled.last())
            assertTrue(focus.handoff in compiled[compiled.lastIndex - 1].toText())
            assertTrue(both.stages.all { it.stageRef in compiled.first().toText() })
            return compile(ContextProjection(h)).also { measured ->
                val wire = ContextBaselineWorkloads.captureWireBody(route, measured.step)
                assertTrue(focus.stageRef in wire && "保".repeat(500) in wire)
            }
        }
        val old = choose(0).budget.prefix!!
        val next = choose(1).budget.prefix!!
        assertTrue(checkNotNull(old.commonTokens(next)) >= 6000)
    }

    @Test
    fun `end phase bounds one generation and old topics can expand without replacing today's goal`() = runTest {
        val raw = ContextHistory(messages, state)
        val history = ContextHistory(messages, raw.editAgreement("never publish", true, raw.branchVersion))
            .changed(1, WorkPatch(endPhase = true)).changed(3, WorkPatch(goal = "complete B"))
        val calls = mutableListOf<List<UIMessage>>()
        val manager = ContextManager(null) { source, _ ->
            calls += source.render()
            if (calls.size == 1) aSummary else bSummary
        }
        val first = manager.compact(history, 1, "")
        assertEquals(listOf(a), calls)
        assertEquals(b + current, first.active)
        val second = manager.compact(first, 1, "")
        assertEquals(listOf(a, b), calls)
        val reboot = ContextHistory(messages, readContext(JsonInstant.encodeToString(second.state), second.chat().messageNodes))
        val (old, recent) = reboot.stages
        assertEquals(listOf(2, 2), reboot.stages.map { it.covered.size })
        assertEquals(history.work, reboot.work)
        assertTrue(reboot.work.agreement!!.locked)
        val prompt = reboot.sent()
        assertTrue(old.stageRef in prompt && recent.stageRef in prompt && bSummary in prompt)
        assertTrue("苹果配色" in prompt && "青色已确认" !in prompt)
        val ask = ContextHistory(messages + UIMessage.user("苹果的旧决定呢？"), reboot.state).sent()
        assertTrue(aSummary in ask && "Draft not verified" !in ask)
        assertTrue("Goal: complete B" in ask && "never publish" in ask)
        val revised = ContextHistory(messages, reboot.state.revise(old.id, "Corrected"))
        assertEquals(recent, revised.stages.last())
        assertTrue("苹果配色" !in revised.sent())
        assertEquals(a + current, ContextHistory(messages, revised.state.revise(old.id, null)).active)
        assertEquals(old.id, reboot.statusFor(a[0].id)?.handoffId)
        assertEquals(recent.id, reboot.statusFor(b[0].id)?.handoffId)
    }

    @Test
    fun `selected middle stage is not prefix progress and does not inherit skipped or neighboring dependencies`() = runTest {
        val h = ContextHistory(messages, state).changed(1, WorkPatch(endPhase = true)).changed(3, WorkPatch(endPhase = true))
        val manager = ContextManager(null) { source, _ -> assertEquals(b, source.render()); bSummary }
        val middle = manager.compact(h, 0, "", range = HandoffRange.Phase(b.last().id))
        val entry = middle.stages.single()
        assertEquals(b.map { it.id }, entry.covered.map { it.id })
        assertEquals(a + current, middle.active)
        assertEquals(middle.active, manager.compact(h, 0, "", range = HandoffRange.Messages(b.first().id, b.last().id)).active)
        val missing = HandoffRange.Messages(Uuid.random(), b.last().id)
        assertNull(h.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, null, range = missing).handoff)
        assertNull(h.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, null, keep = 2,
            range = HandoffRange.Phase(b.last().id)).handoff)
        val all = ContextManager(null) { source, _ -> assertEquals(a, source.render()); aSummary }.compact(middle, 0, "")
        assertEquals(entry, all.stages.last())
        assertTrue(bSummary in all.sent())
        val edited = a.first().copy(parts = listOf(UIMessagePart.Text("correction")))
        for (prefix in listOf(listOf(edited, a.last()), a.take(1), emptyList())) {
            val changed = ContextHistory(prefix + b + current, all.state)
            assertEquals(entry, changed.stages.single())
            assertEquals(prefix + current, changed.active)
            assertFalse("苹果配色" in changed.sent())
        }
        val exclude = all.applyCommand(ContextCommand(a[0].id, all.statusFor(a[0].id)!!.version, ContextAction.EXCLUDE), null)
        assertEquals(entry, exclude.state.checkpoints.single())
        val fork = checkNotNull(all.chat().fork(a.last().id, emptySet()) { it })
        assertEquals(aSummary, ContextHistory(fork).stages.single().handoff)
        assertEquals(listOf(2, 2), all.chat().toDto().handoffs.map { it.messages })
        assertTrue(ContextHistory(a + b.take(1), middle.state).stages.isEmpty())
    }

    @Test
    fun `baseline is not fabricated into stages or fed back to the summary model`() = runTest {
        val legacy = ContextCheckpoint(parentId = null, covered = a.map { CoveredMessage(it.id, 1) }, handoff = "legacy baseline")
        val history = ContextHistory(messages, state.copy(checkpoints = listOf(legacy)))
        val result = ContextManager(null) { source, _ -> assertEquals(b, source.render()); bSummary }.compact(history, 1, "")
        assertEquals(legacy, result.baseline)
        assertEquals(bSummary, result.stages.single().handoff)
        assertTrue(legacy.handoff in result.sent() && bSummary in result.sent())
        assertEquals(legacy.id, result.statusFor(a.first().id)?.handoffId)
        assertEquals(b, result.sourceSlices(result.stages.single()).map { result.byId.getValue(it.messageId) })
        assertEquals(a + current, ContextHistory(messages, result.state.revise(legacy.id, null)).active)
    }

    @Test
    fun `stage directory pages and scoped search lead to exact original words and disappear off branch`() = runTest {
        var live = ContextHistory(messages, state).compacted(2, aSummary).compacted(2, bSummary)
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(temp.root), Uuid.random()) { live.modelBranch }
        val tool = createConversationHistoryTool(reader, stages = { live }) { error("no general snapshot") }
        suspend fun run(action: String, stage: String, offset: Int = 0): JsonObject {
            val response = tool.execute(buildJsonObject {
                put("action", action); put("stage", stage); put("offset", offset); put("limit", 1)
            }).single() as UIMessagePart.Text
            return JsonInstant.parseToJsonElement(response.text).jsonObject
        }
        val index = run("handoff", "index")
        assertEquals("1", index["next_offset"].toString())
        val ref = run("handoff", "index", 1).getValue("results").jsonArray.single().jsonObject.getValue("stage").jsonPrimitive.content
        assertEquals(live.stages.first().stageRef, ref)
        assertEquals("[", run("handoff", ref).getValue("content").jsonPrimitive.content)
        val hit = run("search", ref, 1).getValue("results").jsonArray.single().jsonObject
        val original = hit.getValue("ref").jsonPrimitive.content
        assertEquals(a.first().bodyRef(), original)
        assertEquals(a[0].toText(), reader.read(original).content)
        live = ContextHistory(b + current, live.state)
        assertTrue(runCatching { run("handoff", ref) }.isFailure)
        assertTrue(runCatching { run("search", ref) }.isFailure)
        assertTrue(runCatching { reader.read(original) }.isFailure)
    }

    @Test
    fun `lookup copies never enter a new compressor or replay a revised stage while original calls get refs`() = runTest {
        val first = ContextHistory(messages, state).compacted(2, aSummary)
        val entry = first.stages.single()
        val lookup = UIMessagePart.Tool("s", "conversation_history", """{"action":"handoff","stage":"${entry.stageRef}"}""",
            output = listOf(UIMessagePart.Text("obsolete copy")), stepIndex = 1)
        val call = UIMessagePart.Tool("real", "read", "{}", output = listOf(UIMessagePart.Text("actual evidence")), stepIndex = 2)
        val reply = UIMessage.assistant("").copy(parts = listOf(lookup, call), committedPartCount = 2)
        val visible = ContextHistory(messages + reply, first.state)
        assertEquals(lookup, visible.active.last().getTools().first())
        val revised = ContextHistory(visible.branch, visible.state.revise(entry.id, "updated"))
        assertTrue(runCatching { revised.stage(entry.stageRef) }.isFailure)
        assertFalse("obsolete copy" in revised.active.last().toString())
        assertEquals(lookup, revised.original.last().getTools().first())
        val input = compressionMessages(listOf(reply), "instructions")
        assertFalse("obsolete copy" in input.toString())
        assertTrue("actual evidence" in input.toString())
        assertTrue(historyRef(reply.id, call) in input.last().toText())
        assertEquals(listOf("s", "real"), input.flatMap { it.getTools() }.map { it.toolCallId })
    }

    @Test
    fun `closed operations stay protected without locking the reply or later completed batches`() = runTest {
        fun done(step: Int) = UIMessagePart.Tool("c$step", "read", "{}", stepIndex = step,
            output = listOf(UIMessagePart.Text("done $step".repeat(160))))
        val old = listOf(
            done(0).copy(approvalState = ToolApprovalState.Denied("leave it")),
            UIMessagePart.Tool("pending", "publish", "{}", stepIndex = 1, retired = true, approvalState = ToolApprovalState.Pending),
            UIMessagePart.Tool("write", "write", "{}", stepIndex = 1, retired = true, outcomeUnknown = true),
            done(1).copy(followingPartCount = 1), UIMessagePart.Text("step tail"),
        )
        val parts = old + done(2) + done(3) + UIMessagePart.Text("finished")
        val reply = UIMessage.assistant("").copy(parts = parts, committedPartCount = parts.size,
            stopReason = AssistantStopReason.COMPLETED)
        val history = ContextHistory(listOf(current, reply), state)
        val status = checkNotNull(history.statusFor(reply.id))
        assertTrue(status.editable)
        assertTrue(reply.id in history.applyCommand(ContextCommand(reply.id, status.version, ContextAction.EXCLUDE), null)
            .state.excludedMessages)
        assertEquals(1, pendingMemoryTurns(history.branch, 0, 0).totalTurns)
        val cut = old.size + 1
        assertEquals(listOf(cut), ContextPlanner.completedPrefixes(history).map { it.throughParts })
        val manager = ContextManager(null) { source, _ ->
            assertEquals(listOf(done(2)), source.messages.last().parts)
            "summarized step 2"
        }
        val result = manager.compact(history, 0, "", range = HandoffRange.Batches(reply.id, cut))
        assertEquals(listOf(old.size), result.stages.single().replaced!!.single().parts)
        assertEquals(old + done(3) + UIMessagePart.Text("finished"), result.active.last().parts)
        assertTrue(ContextPlanner.completedPrefixes(result).isEmpty())
    }

    @Test
    fun `an active middle batch still permits a shorter complete prefix but never a different explicit range`() = runTest {
        fun call(i: Int) = UIMessagePart.Tool("c$i", "read", "{}", stepIndex = i,
            output = listOf(UIMessagePart.Text("result $i")))
        val parts = (1..5).map(::call)
        val reply = UIMessage.assistant("").copy(parts = parts, committedPartCount = parts.size)
        val raw = ContextHistory(listOf(current, reply), state)
        val mark = WorkChange(raw.ids, 4, checkNotNull(raw.workSources.version(4)),
            WorkPatch(activate = historyRef(reply.id, parts[2])))
        val h = ContextHistory(raw.branch, state.copy(work = listOf(mark)))
        val window = ProtectionWindow(h, RequestBudget(1000, 5000, 0, Long.MAX_VALUE))
        assertEquals(2, h.handoffPlan(window, explicit = true)?.batch?.throughParts)
        assertNull(h.handoffPlan(window, explicit = true, range = HandoffRange.Batches(reply.id, 4)))
    }

    @Test
    fun `history lookup results cannot reintroduce excluded or edited evidence into later requests`() = runTest {
        val h = ContextHistory(messages, state)
        val source = a.first()
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(temp.root), Uuid.random()) { h.modelBranch }
        val tool = createConversationHistoryTool(reader) { h.chat().conversationHandoff() }
        suspend fun lookup(action: String) = buildJsonObject {
            put("action", action)
            if (action == "read") put("ref", source.bodyRef())
            if (action == "search") put("query", "苹果")
        }.let { args -> UIMessagePart.Tool(action, tool.name, args.toString(), tool.execute(args)) }
        val calls = listOf("read", "search", "handoff").map { lookup(it) }
        val reply = UIMessage.assistant("").copy(parts = calls, committedPartCount = calls.size)
        val visible = ContextHistory(messages + reply, state)
        assertEquals(calls, visible.active.last().getTools())
        val excluded = visible.applyCommand(ContextCommand(source.id,
            visible.statusFor(source.id)!!.version, ContextAction.EXCLUDE), null)
        val edited = source.copy(parts = listOf(UIMessagePart.Text("updated")))
        // The compressor already suppresses these copies, so an independent card that skipped
        // the original source must remain usable even when the source is later excluded.
        assertFalse("青色" in compressionMessages(listOf(reply), "handoff").toString())
        val copied = visible.compacted(1, "lookup completed", offset = messages.size)
        val hidden = ContextHistory(visible.original, copied.state.copy(excludedMessages = setOf(source.id)))
        assertEquals(copied.stages, hidden.stages)
        assertFalse("青色" in hidden.sent())
        for (view in listOf(excluded, ContextHistory(listOf(edited) + messages.drop(1) + reply, state))) {
            val replay = view.active.last().getTools()
            assertEquals(calls.map { it.toolCallId }, replay.map { it.toolCallId })
            assertFalse(replay.any { "青色" in it.output.toString() })
            assertEquals(calls, view.original.last().getTools())
        }
    }

    @Test
    fun `phase end in a parallel batch is rounded once and cannot consume a later step`() = runTest {
        fun tool(id: String, step: Int) = UIMessagePart.Tool(id, id, "{}", stepIndex = step,
            output = listOf(UIMessagePart.Text("ok".repeat(160))))
        val reply = UIMessage.assistant("").copy(committedPartCount = 4,
            parts = listOf(tool("session_state", 1), tool("sibling", 1), tool("next", 2), tool("latest", 3)))
        val h = ContextHistory(listOf(current, reply), state).changed(1, WorkPatch(endPhase = true))
        val range = HandoffRange.Phase(reply.id)
        val preview = h.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, null)
        assertEquals(2, preview.handoff?.batch?.throughParts)
        val result = ContextManager(null) { _, _ -> "one step" }.compact(h, 0, "", range = range)
        assertEquals(reply.parts.drop(2), result.active.last().parts)
        assertNull(result.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, null, range = range).handoff)
        val closed = ContextHistory(h.branch + UIMessage.user("next request"), state)
        val old = closed.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, null, keep = 1,
            range = HandoffRange.Batches(reply.id, 2))
        assertEquals(listOf(0, 1), old.handoff?.slices?.single()?.parts)
    }

    @Test
    fun `batch handoff binds read-only question and exact completed groups without indexing future text`() = runTest {
        fun call(id: String, step: Int) = UIMessagePart.Tool(id, "tool", "{}", stepIndex = step,
            output = listOf(UIMessagePart.Text("done $id".repeat(160))))
        val parts = listOf(UIMessagePart.Text("first evidence"), call("a", 1), call("b", 1),
            UIMessagePart.Text("future secret"), call("c", 2))
        val reply = UIMessage.assistant("").copy(parts = parts, committedPartCount = parts.size)
        val h = ContextHistory(listOf(current, reply), state)
        var calls = 0
        val manager = ContextManager(null) { source, _ -> calls++; assertEquals(current, source.messages.first()); "step one" }
        assertTrue(runCatching { manager.compact(h, 0, "", range = HandoffRange.Batches(reply.id, 2)) }.isFailure)
        val result = manager.compact(h, 0, "", range = HandoffRange.Batches(reply.id, 3))
        assertEquals(1, calls)
        val stage = result.stages.single()
        assertEquals(listOf(current.id, reply.id), stage.evidence!!.map { it.messageId })
        assertEquals(listOf(0, 1, 2), stage.replaced!!.single().parts)
        assertTrue(stage.covered.isEmpty())
        assertEquals(current, result.active.first())
        assertEquals(1, result.statusFor(current.id)?.exclusionHandoffs)
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(temp.root), Uuid.random()) { result.modelBranch }
        val sources = { result.sourceSlices(stage) }
        val hit = reader.search("first", stage = sources).hits.single()
        assertEquals("first evidence", reader.read(hit.ref).content)
        assertTrue(reader.search("future", stage = sources).hits.isEmpty())
        assertEquals(listOf("a", "b"), reader.search("", stage = sources).hits.mapNotNull { it.source.callId })
        val changed = reply.copy(parts = parts.take(3) + UIMessagePart.Text("changed") + parts.last())
        assertEquals(stage, ContextHistory(listOf(current, changed), result.state).stages.single())
        val question = current.copy(parts = listOf(UIMessagePart.Text("different")))
        assertTrue(ContextHistory(listOf(question, reply), result.state).stages.isEmpty())
        assertTrue(ContextHistory(h.branch, result.state.copy(excludedMessages = setOf(current.id))).stages.isEmpty())
    }
}
