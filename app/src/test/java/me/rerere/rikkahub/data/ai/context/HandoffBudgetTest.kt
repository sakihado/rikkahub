package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.compressionMessages
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class HandoffBudgetTest {
    private val state = ConversationContext(policy = ConversationContextPolicy(triggerTokens = 800, keepRecentAgentSteps = 1))
    private val model = Model(contextLength = 8192)
    private val current = UIMessage.user("preserve this request")

    @Test
    fun `folded inputs and trimmed outputs count as sent in auto planning and manual records`() = runTest {
        val call = UIMessagePart.Tool("id", "workspace_shell", "x".repeat(24000),
            output = listOf(UIMessagePart.Text("y".repeat(24000))), stepIndex = 1)
        val old = UIMessage.assistant("").copy(parts = listOf(call))
        val recent = UIMessage.assistant("").copy(parts = listOf(call.copy(toolCallId = "last", input = "{}",
            output = listOf(UIMessagePart.Text("ok")))))
        val messages = listOf(UIMessage.user("first"), old, UIMessage.user("second"),
            UIMessage.assistant("证".repeat(3000)), UIMessage.user("last"), recent, current)
        val history = ContextHistory(messages, state).manualTrim(null, 1)
        assertTrue(history.state.trimmed.single().foldCall)
        val payload = ContextProjection(history).render().requestHistory()
        val costs = StepRequest(payload, TextGenerationParams(model)).measure(null).budget.costs!!
        assertTrue(costs.references > 0 && costs.toolInput < 100 && costs.toolOutput < 100)
        val chat = RequestBudget(1100, 8000, 0, Long.MAX_VALUE)
        val window = ProtectionWindow(history, chat)
        val plan = requireNotNull(history.handoffPlan(window, budget = HandoffBudget(model, chat = chat, target = window.target)))
        assertEquals(4, plan.count)
        assertTrue(plan.estimatedTokens in 3000..3500)
        assertFalse(plan.projection.render().requestHistory().toString().contains("x".repeat(500)))
        val result = ContextManager(null, manualModel = model) { _, _ -> "summary" }.compact(history, 3, "")
        val record = result.state.records.single()
        assertEquals(ContextProjection(history).render().requestHistory().messageTokens().toInt(), record.before)
        assertEquals(ContextProjection(result).render().requestHistory().messageTokens().toInt(), record.after)
        assertTrue(record.before < 4000)
        assertEquals(call, history.original[1].parts.single())
    }

    @Test
    fun `independent stage neither spends nor credits the previous summary`() = runTest {
        val h = ContextHistory(listOf(UIMessage.user("prior"), UIMessage.assistant("done"),
            UIMessage.user("a"), UIMessage.assistant("甲".repeat(1500)),
            UIMessage.user("b"), UIMessage.assistant("乙".repeat(1500)), current), state).compacted(2, "旧".repeat(1800))
        val chat = RequestBudget(1300, 8000, 0, Long.MAX_VALUE)
        val window = ProtectionWindow(h, chat)
        val budget = HandoffBudget(model, chat = chat, target = window.target)
        val plan = requireNotNull(h.handoffPlan(window, budget = budget))
        assertEquals(2, plan.offset)
        assertEquals(2, plan.count) // the writing target, not the 2048 safety reserve, suffices
        assertEquals(384, plan.projection.summaryTarget)
        assertTrue(plan.estimatedNetTokens in 800L..1200L)
        assertFalse(plan.projection.render().any { "旧" in it.toText() })
        val input = compressionMessages(plan.projection.render(), buildCompressPrompt("", targetTokens = plan.projection.summaryTarget))
        val expected = AppRequestMeter.prepareCompressionStep(input, TextGenerationParams(model), ProviderSetting.OpenAI())
        assertEquals(expected.budget.inputTokens, plan.inputTokens)
        assertTrue(plan.inputTokens < plan.estimatedTokens + 1800)
    }

    @Test
    fun `compressor window and user instructions limit manual selection without splitting turns or probing the model`() = runTest {
        val messages = List(5) { i -> listOf(UIMessage.user("q$i"), UIMessage.assistant("文".repeat(1450))) }.flatten() + current
        val h = ContextHistory(messages, state)
        var calls = 0
        val instructions = "保".repeat(1500)
        val manager = ContextManager(null, manualModel = model) { projection, prompt ->
            calls++
            assertEquals(instructions, prompt)
            assertEquals(messages.take(4), projection.messages)
            "summary"
        }
        val result = manager.compact(h, 1, instructions)
        assertEquals(messages.drop(4), result.active)
        val error = runCatching { manager.compact(h, 1, "大".repeat(8000)) }.exceptionOrNull()
        assertEquals("INPUT_WINDOW_EXCEEDED", (error as DiagnosticErrorCode).errorCode)
        assertEquals(1, calls)
        assertTrue(h.checkpoints.isEmpty())
    }

    @Test
    fun `summary uses its own reservation and independently enforces both strict and channel input caps`() = runTest {
        val limited = model.copy(providerInputLimit = 5000)
        val provider = ProviderSetting.OpenAI()
        val step = AppRequestMeter.prepareCompressionStep(listOf(current), TextGenerationParams(limited, maxTokens = 6200), provider, 4800)
        assertEquals(2048, step.budget.capacity?.outputReserve)
        assertEquals(4800, step.budget.inputLimit)
        assertEquals(1992, StepRequest(listOf(current), TextGenerationParams(limited, maxTokens = 6200))
            .measure(provider, meter = AppRequestMeter).budget.inputLimit)
        val history = ContextHistory(listOf(UIMessage.user("old"), UIMessage.assistant("字".repeat(2000)), current),
            state.copy(policy = state.policy.copy(strictInputTokens = 1500)))
        val blocked = runCatching {
            ContextManager(provider, manualModel = limited, meter = AppRequestMeter) { _, _ -> error("must not dispatch") }.compact(history, 1, "")
        }.exceptionOrNull()
        assertEquals("INPUT_WINDOW_EXCEEDED", (blocked as DiagnosticErrorCode).errorCode)
    }

    @Test
    fun `body limit independently shrinks the plan at whole turns`() = runTest {
        val large = "x".repeat(550000)
        val messages = listOf(UIMessage.user("a"), UIMessage.assistant(large), UIMessage.user("b"), UIMessage.assistant(large), current)
        val h = ContextHistory(messages, state)
        val plan = requireNotNull(h.planMaintenance(
            MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, null, model = Model(contextLength = 500000, requestSizeLimitMb = 1),
        ).handoff)
        assertEquals(2, plan.count)
        assertEquals(messages.take(2), plan.projection.messages)
    }

    @Test
    fun `long running task falls back to the preceding complete batch without consuming the question`() = runTest {
        fun call(id: String, step: Int) = UIMessagePart.Tool(id, "tool", "{}",
            output = listOf(UIMessagePart.Text("测".repeat(1400))), stepIndex = step)
        val tools = listOf(call("a", 1), call("b", 1), call("c", 2), call("d", 2), call("e", 3))
        val reply = UIMessage.assistant("").copy(parts = tools, committedPartCount = tools.size)
        val h = ContextHistory(listOf(UIMessage.user("指".repeat(1000)), reply), state)
        val window = ProtectionWindow(h, RequestBudget(8200, 8100, 0, Long.MAX_VALUE))
        val plan = requireNotNull(h.handoffPlan(window, budget = HandoffBudget(model)))
        assertEquals(2, plan.batch?.throughParts)
        assertEquals(listOf(0, 1), plan.slices.single().parts)
        assertEquals(h.original.first(), plan.projection.messages.first())
        assertTrue(plan.estimatedTokens < 3000)
        val next = h.compacted(plan.count, "work so far", plan.batch, plan.slices)
        assertEquals(h.original.first(), next.active.first())
        assertEquals(tools.drop(2), next.active.last().parts)
    }

    @Test
    fun `byte pressure relaxes the recent turn only when the normal cut cannot relieve it`() = runTest {
        val messages = listOf(UIMessage.user("first"), UIMessage.assistant("小".repeat(1000)),
            UIMessage.user("last"), UIMessage.assistant("长".repeat(5000)), current)
        val h = ContextHistory(messages, state.copy(policy = state.policy.copy(triggerTokens = 8000)))
        suspend fun prepare(over: Long): PreparedContext {
            val manager = ContextManager(null) { _, _ -> "done" }
            return manager.prepare(h, { throw it }) { projection ->
                val request = StepRequest(projection.render(), TextGenerationParams(Model(contextLength = 32000))).measure(null)
                val body = if (projection.checkpoint == null) 20000L + over else 1000L
                request.copy(budget = request.budget.copy(bodyBytes = body, bodyLimit = 20000L))
            }
        }
        val small = prepare(500)
        assertFalse(requireNotNull(small.record).softRelaxed)
        assertEquals(2, small.state.checkpoints.single().covered.size)
        val large = prepare(6000)
        assertTrue(requireNotNull(large.record).softRelaxed)
        assertEquals(4, large.state.checkpoints.single().covered.size)
        assertEquals(current, large.request.messages.last())
    }

    @Test
    fun `batch selection stops at the first sufficient complete step`() = runTest {
        val tools = (1..5).map { step -> UIMessagePart.Tool("c$step", "tool", "{}",
            output = listOf(UIMessagePart.Text("测".repeat(1300))), stepIndex = step) }
        val h = ContextHistory(listOf(current, UIMessage.assistant("").copy(parts = tools, committedPartCount = 5)), state)
        val chat = RequestBudget(700, 7900, 0, Long.MAX_VALUE)
        val window = ProtectionWindow(h, chat)
        val budget = HandoffBudget(model, chat = chat, target = window.target)
        val plan = requireNotNull(h.handoffPlan(window, budget = budget))
        assertEquals(1, plan.batch?.throughParts)
        assertEquals(listOf(0), plan.slices.single().parts)
    }

    @Test
    fun `overflow of first whole turn skips summary when chat still fits`() = runTest {
        val history = ContextHistory(listOf(UIMessage.user("x"), UIMessage.assistant("文".repeat(6500)), current), state)
        val manager = ContextManager(null) { _, _ -> throw AssertionError("no fitting history") }
        val result = manager.prepare(history, { throw it }) { projection ->
            StepRequest(projection.render(), TextGenerationParams(model, maxTokens = 500)).measure(null)
        }
        assertTrue(result.budget.fits)
        assertEquals(history.original, result.request.messages)
        assertTrue(result.state.checkpoints.isEmpty())
    }
}
