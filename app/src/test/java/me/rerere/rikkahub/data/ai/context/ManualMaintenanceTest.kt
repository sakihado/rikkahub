package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.isOmitted
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.WorkChange
import me.rerere.rikkahub.data.model.WorkPatch
import me.rerere.rikkahub.data.model.restoreAttachment
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ManualMaintenanceTest {
    private val model = Model()
    private val state = ConversationContext(policy = ConversationContextPolicy(enabled = false, keepRecentAgentSteps = 1))
    private val trim = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY)
    private val question = UIMessage.user("Check the files")
    private fun tool(step: Int) = UIMessagePart.Tool(
        toolCallId = Uuid.random().toString(), toolName = "workspace_shell", stepIndex = step, input = "private input",
        output = listOf(UIMessagePart.Text("private content".repeat(1000))),
    )
    private fun reply() = UIMessage.assistant("").copy(
        parts = listOf(tool(1), tool(1), tool(2), tool(3)), committedPartCount = 4,
    )
    private suspend fun ContextHistory.plan(options: MaintenanceOptions, origin: MaintenanceOrigin = MaintenanceOrigin.USER) =
        planMaintenance(origin, options.intent, null, model = model, options = options, instructions = options.focus)

    @Test
    fun `identical debug and user selections cannot split parallel groups or escalate a short trim`() = runTest {
        val answer = reply()
        val history = ContextHistory(listOf(question, answer), state)
        val options = trim.copy(scope = MaintenanceScope.BATCHES, messageId = answer.id, throughParts = 2,
            goal = MaintenanceGoal.RELEASE, tokens = 1_000_000)
        val plan = history.plan(options)
        val preview = plan.preview(model, null)
        assertEquals(preview, history.plan(options, MaintenanceOrigin.DEBUG).preview(model, null))
        assertEquals(listOf(2, 3), preview.rows.last().cuts)
        assertEquals(listOf(0, 1), plan.targets.map { it.partIndex })
        assertFalse(preview.requiresModel)
        assertTrue(checkNotNull(preview.shortfall) > 0)
        assertFalse(JsonInstant.encodeToString(preview).contains("private"))
        assertTrue(history.plan(options.copy(throughParts = 1)).targets.isEmpty())
        assertTrue(history.plan(trim.copy(keepSteps = 2)).targets.all { it.stepIndex == 1 })
        val result = ContextManager(null) { _, _ -> error("never call") }.applyManual(plan, System.nanoTime())
        val record = result.state.records.single()
        assertEquals(preview.estimatedNetTokens, (record.before - record.after).toLong())
        assertEquals(preview.shortfall, record.shortfall)
        assertTrue(result.state.trimmed.all { it.manual })
        assertEquals(2, result.state.trimmed.size)
        assertTrue(history.state.trimmed.isEmpty())
    }

    @Test
    fun `explicit bounds and temporary protection apply before selection and never relax`() = runTest {
        val first = reply()
        val middle = UIMessage.user("middle")
        val second = reply()
        val old = listOf(question, first, middle, second)
        val now = UIMessage.user("next")
        val history = ContextHistory(old + now, state)
        val before = trim.copy(scope = MaintenanceScope.BEFORE, messageId = middle.id)
        assertEquals(setOf(first.id), history.plan(before).targets.map { it.messageId }.toSet())
        assertTrue(history.plan(before.copy(protect = listOf(first.id))).targets.isEmpty())
        assertEquals(setOf(first.id), history.plan(trim.copy(keepTurns = 1)).targets.map { it.messageId }.toSet())
        assertEquals(setOf(second.id), history.plan(trim.copy(scope = MaintenanceScope.MESSAGE, messageId = second.id))
            .targets.map { it.messageId }.toSet())
        val excluded = ContextHistory(history.original, state.copy(excludedMessages = setOf(middle.id)))
        assertTrue(runCatching { excluded.plan(before) }.isFailure)
        val phase = trim.copy(scope = MaintenanceScope.PHASE, messageId = second.id)
        assertTrue(history.plan(phase).targets.isEmpty())
        val work = listOf(2, 4).map { length -> WorkChange(history.ids.take(length), 4,
            checkNotNull(history.workSources.version(4, length)), WorkPatch(endPhase = true)) }
        val closed = ContextHistory(history.original, state.copy(work = work))
        assertEquals(setOf(second.id), closed.plan(phase).targets.map { it.messageId }.toSet())
        val handoff = closed.plan(phase.copy(intent = MaintenanceIntent.HANDOFF, protect = listOf(middle.id)))
        assertEquals(listOf(second.id), handoff.handoff?.slices?.map { it.messageId })
        assertTrue(closed.state.pins.isEmpty())
    }

    @Test
    fun `150K history goal proposes one summary and reports actual shortfall without retry`() = runTest {
        val old = UIMessage.assistant("early condition ".repeat(14_000))
        val recent = UIMessage.assistant("last condition ".repeat(1_000))
        val current = UIMessage.user("protected payload ".repeat(38_000))
        val history = ContextHistory(listOf(question, old, UIMessage.user("next"), recent, current), state)
        val finished = MaintenanceOptions(MaintenanceIntent.FINISHED, MaintenanceScope.ALL)
        val goal = finished.copy(intent = MaintenanceIntent.TARGET, goal = MaintenanceGoal.SIZE, tokens = 150_000)
        val plan = history.plan(goal)
        val preview = plan.preview(model, null)
        assertEquals(150_000, preview.target)
        assertTrue(preview.requiresModel)
        assertTrue(preview.shortfall!! > 0)
        assertEquals(listOf(question, old), plan.handoff!!.projection.messages)
        assertTrue(history.plan(finished).requiresModel)
        assertFalse(history.plan(goal.copy(toolsOnly = true)).requiresModel)
        assertFalse(history.plan(goal.copy(tokens = 400_000)).preview(model, null).canApply)
        assertFalse(history.plan(goal.copy(scope = MaintenanceScope.MESSAGE, messageId = recent.id)).requiresModel)
        assertTrue(runCatching { preview.requireApproval(goal, preview.version, false) }.isFailure)
        for (option in listOf(goal.copy(includeRecent = true), goal.copy(includeAttachments = true),
            goal.copy(protect = listOf(recent.id)), goal.copy(scope = MaintenanceScope.BEFORE, messageId = current.id))) {
            val changed = history.plan(option)
            if (option.includeRecent) assertTrue(recent in changed.handoff!!.projection.messages)
            assertTrue(runCatching { changed.preview(model, null).requireApproval(option, preview.version, true) }.isFailure)
        }
        val edited = old.copy(parts = listOf(UIMessagePart.Text("other condition ".repeat(14_000))))
        val updated = history.copy(original = history.original.map { if (it == old) edited else it })
        assertTrue(runCatching { updated.plan(goal).preview(model, null).requireApproval(goal, preview.version, true) }.isFailure)
        var calls = 0
        val applied = ContextManager(null) { _, _ -> calls++; "longer than expected ".repeat(3000) }
            .applyManual(plan, System.nanoTime())
        assertEquals(1, calls)
        val record = applied.state.records.single()
        assertEquals("handoff", record.result)
        assertEquals(1, record.summaryCalls)
        assertEquals(record.after - 150_000L, record.shortfall)
        assertEquals(1, applied.state.checkpoints.size)
        println("C10 target ${preview.before} -> ${preview.before - preview.estimatedNetTokens} -> ${record.after}, short=${record.shortfall}")
    }

    @Test fun `a finished phase never buys a second summary and size may stop at an earlier exchange`() = runTest {
        val earlier = UIMessage.assistant("old findings ".repeat(1800))
        val later = UIMessage.assistant("new findings ".repeat(2300))
        val rows = listOf(question, earlier, UIMessage.user("again"), later, UIMessage.user("new task"))
        val base = ContextHistory(rows, state)
        val end = WorkChange(base.ids.take(2), 1, checkNotNull(base.workSources.version(1, 2)), WorkPatch(endPhase = true))
        val history = base.copy(state = state.copy(work = listOf(end)))
        val size = MaintenanceOptions(MaintenanceIntent.TARGET, MaintenanceScope.ALL, includeRecent = true,
            goal = MaintenanceGoal.SIZE, tokens = 1)
        val selected = history.plan(size)
        assertEquals(listOf(question, earlier), selected.handoff!!.projection.messages)
        assertEquals("single_handoff", selected.preview(model, null).limitation)
        val targeted = history.plan(size.copy(scope = MaintenanceScope.PHASE, messageId = earlier.id))
        assertEquals(selected.handoff!!.slices, targeted.handoff!!.slices)
        val called = mutableListOf<List<UIMessage>>()
        val applied = ContextManager(null) { source, _ -> called.add(source.messages); "summary" }
            .applyManual(selected, System.nanoTime())
        assertEquals(listOf(listOf(question, earlier)), called)
        assertTrue(later in applied.active)
        assertTrue(applied.state.records.single().shortfall!! > 0)
        val minimum = base.plan(size.copy(goal = MaintenanceGoal.RELEASE, tokens = 1))
        assertEquals(listOf(question, earlier), minimum.handoff!!.projection.messages)
    }

    @Test
    fun `smart is a free no-op at low pressure and binds a paid call to choices target and scope`() = runTest {
        val large = UIMessage.assistant("long evidence".repeat(7000))
        val history = ContextHistory(listOf(question, large, UIMessage.user("continue")), state)
        val options = MaintenanceOptions(scope = MaintenanceScope.ALL)
        var calls = 0
        val manager = ContextManager(null) { source, focus ->
            calls++
            assertEquals(listOf(question, large), source.messages)
            assertEquals("preserve decisions", focus)
            "summary"
        }
        val idle = history.plan(options)
        assertFalse(idle.preview(model, null).canApply)
        assertSame(history, manager.applyManual(idle, System.nanoTime()))
        val goal = options.copy(goal = MaintenanceGoal.SIZE, tokens = 2000, focus = "preserve decisions")
        val paid = history.plan(goal)
        val preview = paid.preview(model, null)
        assertTrue(preview.requiresModel)
        assertTrue(runCatching { preview.requireApproval(goal, preview.version, false) }.isFailure)
        for (changed in listOf(history.plan(goal.copy(focus = "other")).preview(model, null),
            history.plan(goal.copy(tokens = 1999)).preview(model, null), paid.preview(Model(), null))) {
            assertTrue(runCatching { changed.requireApproval(goal, preview.version, true) }.isFailure)
        }
        assertEquals(0, calls)
        preview.requireApproval(goal, preview.version, true)
        val result = manager.applyManual(paid, System.nanoTime())
        assertEquals(1, calls)
        assertEquals(false, result.checkpoint?.automatic)
        assertEquals("handoff", result.state.records.single().result)
        val explicit = options.copy(intent = MaintenanceIntent.HANDOFF)
        val requested = history.plan(explicit).preview(model, null)
        assertTrue(requested.requiresModel)
        requested.requireApproval(explicit, requested.version, false)
        assertNull(history.plan(explicit.copy(keepTurns = 1)).handoff)
    }

    @Test
    fun `smart reuses a whole eligible stage locally without crossing the selected boundary`() = runTest {
        val answer = UIMessage.assistant("original evidence".repeat(3000))
        val now = UIMessage.user("new task")
        val history = ContextHistory(listOf(question, answer, now), state)
        val stage = checkNotNull(history.compacted(2, "already summarized", automatic = true).checkpoint)
        val restored = ContextHistory(history.original, state.copy(checkpoints = listOf(stage.copy(expanded = true))))
        val options = MaintenanceOptions(scope = MaintenanceScope.BEFORE, messageId = now.id,
            goal = MaintenanceGoal.RELEASE, tokens = 500)
        val plan = restored.plan(options)
        val preview = plan.preview(model, null)
        assertEquals(1, preview.reused)
        assertTrue(preview.canApply)
        assertFalse(preview.requiresModel)
        val result = ContextManager(null) { _, _ -> error("no billable generation") }.applyManual(plan, System.nanoTime())
        assertEquals("reused", result.state.records.single().result)
        assertEquals(listOf(now), result.active)
        assertTrue(restored.plan(options.copy(messageId = answer.id)).reused.isEmpty())
        assertTrue(restored.plan(options.copy(protect = listOf(question.id))).reused.isEmpty())
        assertTrue(restored.plan(options.copy(intent = MaintenanceIntent.TRIM_ONLY)).reused.isEmpty())
    }

    @Test
    fun `omitting an old attachment does not erase the selected phase or current notes`() = runTest {
        val image = UIMessagePart.Image("data:image/png;base64," + "A".repeat(2048))
        val first = question.copy(parts = question.parts + image)
        val end = UIMessage.assistant("research done")
        val base = ContextHistory(listOf(first, end, UIMessage.user("continue"), UIMessage.assistant("working")), state)
        fun change(length: Int, patch: WorkPatch) = WorkChange(base.ids.take(length), 1,
            checkNotNull(base.workSources.version(1, length)), patch)
        val chat = ContextHistory(base.original, state.copy(work = listOf(change(2, WorkPatch(endPhase = true)),
            change(4, WorkPatch(goal = "ship")))))
        val options = trim.copy(scope = MaintenanceScope.PHASE, messageId = end.id, includeAttachments = true)
        val local = chat.plan(options)
        assertEquals(1, local.attachments.size)
        assertEquals("ship", local.candidate.work.task.goal)
        assertEquals(end.id, local.candidate.work.phaseEnd?.branch?.last())
        val omitted = local.candidate.original
        // Older clients bound notes to the exact omission flags. New ones follow the original.
        val legacy = WorkSources(omitted, emptySet(), legacy = true)
        val oldNote = chat.state.work.last().copy(version = checkNotNull(legacy.version(1)))
        assertEquals("ship", ContextHistory(omitted, state.copy(work = listOf(oldNote))).work.task.goal)
        val restored = omitted.first().copy(parts = omitted.first().parts.map { it.restoreAttachment() })
        assertEquals(first, restored)
        assertEquals(base.workSources.version(1), local.candidate.workSources.version(1))
        val paid = chat.plan(options.copy(intent = MaintenanceIntent.HANDOFF))
        assertTrue(paid.requiresModel)
        assertEquals(1, paid.attachments.size)
        assertFalse(paid.handoff!!.projection.messages.any { image in it.parts })
        val changed = ContextHistory(listOf(first.copy(parts = question.parts + image.copy(url = "data:image/png;base64,AA"))) +
            base.original.drop(1), local.candidate.state)
        assertNull(changed.work.task.goal)
    }

    @Test
    fun `invalid or ambiguous phase is not silently accepted as another phase in the same answer`() = runTest {
        val answer = reply()
        val base = ContextHistory(listOf(question, answer, UIMessage.user("continue")), state)
        val ends = listOf(2, 3).map { n -> WorkChange(base.ids.take(2), n,
            checkNotNull(base.workSources.version(n, 2)), WorkPatch(endPhase = true)) }
        val history = ContextHistory(base.original, state.copy(work = ends))
        val options = trim.copy(scope = MaintenanceScope.PHASE, messageId = answer.id)
        val preview = history.plan(options).preview(model, null)
        assertFalse(preview.rows.single { it.messageId == answer.id }.phase)
        assertFalse(preview.canApply)
        assertFalse(history.plan(options.copy(intent = MaintenanceIntent.HANDOFF)).requiresModel)
    }

    @Test
    fun `attachment omission is opt in and never replaces the current task or an unavailable handoff`() = runTest {
        val media = UIMessagePart.Image("data:image/png;base64," + "A".repeat(2048))
        val old = UIMessage.user("old").copy(parts = listOf(media))
        val latest = old.copy(id = Uuid.random())
        val history = ContextHistory(listOf(old, latest), state)
        assertTrue(history.plan(trim).attachments.isEmpty())
        val options = trim.copy(includeAttachments = true)
        val local = history.plan(options)
        assertEquals(old.id, local.attachments.single().messageId)
        assertTrue(local.candidate.branch.first().parts.single().isOmitted())
        assertFalse(history.branch.first().parts.single().isOmitted())
        val explicit = history.plan(options.copy(intent = MaintenanceIntent.HANDOFF))
        assertFalse(explicit.requiresModel)
        assertSame(history, explicit.candidate)
        assertTrue(history.plan(options.copy(protect = listOf(old.id))).attachments.isEmpty())
    }
}
