package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.evidence
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.ai.tools.REQUEST_COMPACTION
import me.rerere.rikkahub.data.ai.tools.RequestCompactionTool
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.WorkChange
import me.rerere.rikkahub.data.model.WorkPatch
import me.rerere.rikkahub.data.model.withRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Clock
import kotlin.uuid.Uuid

class AgentCompactionTest {
    private val state = ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 1))
    private val question = UIMessage.user("keep working")
    private val model = Model(modelId = "fixture", contextLength = 128_000)
    private val request = AgentCompaction("end of research", "decisions")
    private val earlier = listOf(UIMessage.user("old question"), UIMessage.assistant("old answer"))
    private val history = ContextHistory(earlier + question, state)
    private val noCall = ContextManager(null) { _, _ -> throw AssertionError("no paid handoff expected") }

    private suspend fun ContextManager.run(h: ContextHistory, agent: AgentCompaction = request) =
        prepare(h, {}, agent = agent) { StepRequest(it.render(), TextGenerationParams(model)).measure(null) }

    private fun PreparedContext.notice() = request.messages.single { it.isSynthetic && "request_compaction:" in it.toText() }.toText()

    @Test
    fun `no safe range, disabled or too little summary budget keep the task and measure the receipt`() = runTest {
        val empty = noCall.run(ContextHistory(listOf(question), state))
        assertEquals("no_safe_range", empty.record?.result)
        assertTrue("skipped" in empty.notice())
        assertEquals(question, empty.request.messages.first())
        assertEquals(empty.budget.localTokens, empty.request.measure(null).budget.localTokens)
        val disabled = noCall.run(ContextHistory(history.original, state.copy(policy = state.policy.copy(enabled = false))))
        assertTrue("disabled" in disabled.notice())
        assertTrue(disabled.state.checkpoints.isEmpty())
        val localOnly = history.copy(state = state.copy(policy = state.policy.copy(allowHandoff = false,
            triggerTokens = 1000, targetPercent = 95)))
        val denied = noCall.run(localOnly)
        assertTrue("only local" in denied.notice())
        assertTrue(denied.state.checkpoints.isEmpty())
        val retry = noCall.prepare(localOnly, {}, rejected = true, retryReceipt = "local_only") {
            StepRequest(it.render(), TextGenerationParams(model)).measure(null)
        }
        assertTrue("only local" in retry.notice())
        assertTrue(localOnly.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, null).requiresModel)
        val tight = noCall.run(ContextHistory(history.original, state.copy(policy = state.policy.copy(strictInputTokens = 300))))
        assertEquals("handoff_budget", tight.record?.result)
        assertTrue("limit" in tight.notice())
        assertTrue(tight.budget.fits)
        val blocked = ContextHistory(history.original, state.copy(policy = state.policy.copy(strictInputTokens = 1)))
        assertTrue(runCatching { noCall.run(blocked) }.exceptionOrNull() is ContextStateException)
    }

    @Test
    fun `failed handoff does not echo errors or pay again for a reworded request on the same evidence`() = runTest {
        var attempts = 0
        val manager = ContextManager(null) { _, _ -> attempts++; error("private error detail") }
        val failed = manager.run(history)
        assertEquals("handoff_failed", failed.record?.result)
        assertTrue("failed" in failed.notice())
        assertFalse("private" in failed.notice())
        assertTrue(failed.state.checkpoints.isEmpty())
        val recorded = failed.state.withRecord(checkNotNull(failed.record))
        val next = ContextHistory(history.original + UIMessage.assistant("new tail"), recorded)
        val repeat = manager.run(next, AgentCompaction("another reason", "other focus"))
        assertEquals("same_source", repeat.record?.result)
        assertTrue("no new evidence" in repeat.notice())
        assertEquals("new tail", repeat.request.messages.last().toText()) // preserve prefill position
        assertEquals(1, attempts)
        val edited = earlier.last().copy(parts = listOf(UIMessagePart.Text("corrected")))
        manager.run(ContextHistory(listOf(earlier.first(), edited, question), recorded))
        assertEquals(2, attempts)
    }

    @Test
    fun `control traffic alone is not a stage and provider recovery cannot spend another handoff`() = runTest {
        val calls = (1..3).map { step ->
            UIMessagePart.Tool("c$step", REQUEST_COMPACTION, "{}", listOf(UIMessagePart.Text("receipt")), stepIndex = step)
        }
        val reply = UIMessage.assistant("").copy(parts = calls, committedPartCount = calls.size)
        val controls = ContextHistory(listOf(question, reply), state)
        assertEquals("no_safe_range", noCall.run(controls).record?.result)
        val retry = noCall.prepare(history, {}, rejected = true, retryReceipt = "handoff_failed") {
            StepRequest(it.render(), TextGenerationParams(model)).measure(null)
        }
        assertTrue("failed" in retry.notice())
        assertTrue(retry.state.checkpoints.isEmpty())
    }

    @Test
    fun `session updates and history lookups alone are not new evidence for a paid handoff`() = runTest {
        val calls = listOf("session_state", "conversation_history", REQUEST_COMPACTION).mapIndexed { i, name ->
            UIMessagePart.Tool("t$i", name, "{}", listOf(UIMessagePart.Text("receipt")), stepIndex = i + 1)
        }
        val reply = UIMessage.assistant("").copy(parts = calls, committedPartCount = calls.size)
        val result = noCall.run(ContextHistory(listOf(question, reply), state))
        assertEquals("no_safe_range", result.record?.result)
        assertTrue(result.state.checkpoints.isEmpty())
    }

    @Test
    fun `agent skip near the limit can still use a safe local trim and deliver the receipt`() = runTest {
        val calls = listOf("x".repeat(40_000), "latest").mapIndexed { i, text ->
            UIMessagePart.Tool("t$i", "inspect", "{}", listOf(UIMessagePart.Text(text)), stepIndex = i + 1)
        }
        val reply = UIMessage.assistant("").copy(parts = calls, committedPartCount = calls.size)
        val tight = ContextHistory(listOf(question, reply), state.copy(policy = state.policy.copy(strictInputTokens = 3000)))
        val result = noCall.prepare(tight, {}, agent = request) {
            StepRequest(it.render().requestHistory(), TextGenerationParams(model)).measure(null)
        }
        assertEquals("handoff_budget", result.record?.result)
        assertTrue(result.budget.fits)
        assertEquals(0, result.state.trimmed.single().partIndex)
        assertTrue("limit" in result.notice())
        assertTrue(result.request.messages.any { it.id == question.id })
        assertEquals(calls.last(), result.request.messages.flatMap { it.getTools() }.last())
    }

    @Test
    fun `rejection cannot launch a paid stage even without an earlier handoff`() = runTest {
        val long = UIMessage.assistant("old stage".repeat(5000))
        val h = ContextHistory(listOf(earlier.first(), long) + earlier.map { it.copy(id = Uuid.random()) } + question, state)
        val result = noCall.prepare(h, {}, rejected = true) {
            StepRequest(it.render(), TextGenerationParams(model)).measure(null)
        }
        assertTrue(result.state.checkpoints.isEmpty())
        assertEquals(h.original, result.request.messages)
    }

    @Test
    fun `never install an oversized candidate and propagate cancellation`() = runTest {
        val bounded = ContextHistory(history.original, state.copy(policy = state.policy.copy(strictInputTokens = 4_000)))
        val result = ContextManager(null) { _, _ -> "文".repeat(30_000) }.run(bounded)
        assertEquals("handoff_budget", result.record?.result)
        assertTrue(result.state.checkpoints.isEmpty())
        assertEquals(history.original, result.request.messages.dropLast(1))
        val cancelled = ContextManager(null) { _, _ -> throw CancellationException("cancel") }
        assertTrue(runCatching { cancelled.run(history) }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun `only the current local durable receipt can request its closed phase and no history can replay it`() = runTest {
        val end = UIMessage.assistant("phase B".repeat(160))
        val prefix = earlier + UIMessage.user("B") + end
        val base = ContextHistory(prefix, state)
        val changes = listOf(2, 4).map { n ->
            WorkChange(base.ids.take(n), 1, checkNotNull(base.workSources.version(1, n)), WorkPatch(endPhase = true))
        }
        val call = UIMessagePart.Tool("one", REQUEST_COMPACTION,
            """{"reason":"end of research","focus":"decisions","phase":"latest"}""", executionScope = "bound",
            stepIndex = 1, startedAt = Clock.System.now(), outcomeUnknown = true)
        val reply = UIMessage.assistant("").copy(parts = listOf(call), committedPartCount = 1, stepCount = 1)
        var live = reply
        fun current() = ContextHistory(prefix + question + live, state.copy(work = changes))
        val host = RequestCompactionTool()
        val tool = host.definition("bound") { current() to live.id }
        for (invalid in listOf(reply.copy(committedPartCount = 0),
                reply.copy(parts = listOf(call.copy(owner = ToolExecutionOwner.ACP_REMOTE_AGENT))),
                reply.copy(parts = listOf(call.copy(executionScope = "stale"))))) {
            live = invalid
            assertTrue(runCatching { tool.execute(call.inputAsJson()) }.isFailure)
            assertFalse(host.awaitingResult)
        }
        val missing = call.copy(input = call.input.replace("latest", Uuid.random().toString()))
        live = reply.copy(parts = listOf(missing))
        assertTrue("Not accepted" in tool.execute(missing.inputAsJson()).toString())
        assertFalse(host.awaitingResult)
        live = reply
        val receipt = tool.execute(call.inputAsJson())
        live = reply.copy(parts = listOf(call.copy(output = receipt, outcomeUnknown = false, finishedAt = Clock.System.now())))
        assertNull(host.take(current())) // no successful checkpoint yet
        host.committed(live, current())
        val accepted = checkNotNull(host.take(current()))
        assertEquals(HandoffRange.Phase(end.id), accepted.range)
        assertNull(host.take(current()))
        val fresh = RequestCompactionTool()
        fresh.committed(live, current())
        assertNull(fresh.take(current()))
        assertFalse(current().modelBranch.evidence().any { it.name == REQUEST_COMPACTION })
        val selected = ContextManager(null) { source, _ ->
            assertEquals(prefix.takeLast(2), source.messages)
            "phase summary"
        }.run(current(), accepted)
        assertEquals("handoff", selected.record?.result)
        assertEquals(false, selected.state.checkpoints.single().automatic)
        val absent = noCall.run(current(), AgentCompaction("why", "what", HandoffRange.Phase(Uuid.random())))
        assertEquals("no_safe_range", absent.record?.result)
    }
}
