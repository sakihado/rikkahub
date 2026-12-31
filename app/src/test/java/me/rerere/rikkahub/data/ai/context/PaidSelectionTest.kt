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
import me.rerere.rikkahub.data.model.withRecord
import org.junit.Assert.*
import org.junit.Test

class PaidSelectionTest {
    private val settings = TextGenerationParams(Model(contextLength = 128000))
    private val state = ConversationContext(policy = ConversationContextPolicy(triggerTokens = 9000, keepRecentAgentSteps = 1))
    private val current = UIMessage.user("next")
    private val source = ContextHistory(listOf(UIMessage.user("past"), UIMessage.assistant("证".repeat(24000)),
        UIMessage.user("recent"), UIMessage.assistant("近".repeat(5000)), current), state)

    @Test fun paidOnceAndReviewedAgainstTheChosenLocalRequest() = runTest {
        val alternative = object : ResourcePolicy by WorkloadPolicy {
            override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates) =
                WorkloadPolicy.withHandoff(limits, offers, Selection(offers.original, reason = "preference"))
        }
        for (policy in listOf(WorkloadPolicy, alternative)) for (size in listOf(64, 11000, 23900, 25000, -1)) {
            var calls = 0
            var first: StepRequest? = null
            val events = mutableListOf<ResearchEvent>()
            val observer = ContextResearch({ true }, { events += it }, { error("missing event") })
            val manager = ContextManager(null, policy = policy) { projection, _ ->
                calls++
                assertTrue(checkNotNull(projection.summaryTarget) in 5700..5900)
                if (size < 0) throw ContextStateException("INCOMPLETE_HANDOFF", "length")
                "摘".repeat(size)
            }
            suspend fun run(history: ContextHistory) = manager.prepare(history, {}, research = observer) {
                val measured = StepRequest(it.render().requestHistory(), settings).measure(null)
                if (first == null) first = measured.step
                measured.copy(budget = measured.budget.copy(reportedBase = measured.budget.inputTokens))
            }
            val result = run(source)
            val accepted = size == 64 || size == 11000
            assertEquals(accepted, result.state.checkpoints.isNotEmpty())
            val record = checkNotNull(result.record)
            assertEquals(record.afterTrim, events.filterIsInstance<ResearchEvent.Choice>().single().localTokens)
            if (size > 0) assertEquals(accepted, events.filterIsInstance<ResearchEvent.Review>().single().accepted)
            if (!accepted) {
                assertSame(first, result.request)
                val repeat = run(source.copy(state = result.state.withRecord(record)))
                assertEquals("same_source", repeat.record?.result)
            } else assertTrue(record.after < record.afterTrim)
            assertEquals(1, calls)
        }
    }

    @Test fun capAndSafetyReserveAreNotTheWritingGoal() = runTest {
        for (route in listOf(ProviderSetting.OpenAI(), ProviderSetting.Claude(), ProviderSetting.Google())) {
            val small = settings.copy(maxTokens = 64)
            val error = runCatching {
                ContextManager(route, manualModel = settings.model, manualParams = small, meter = AppRequestMeter) { _, _ ->
                    error("no dispatch when the whole turn cannot fit")
                }.compact(source, 1, "")
            }.exceptionOrNull()
            assertEquals("HANDOFF_OUTPUT_LIMIT", (error as ContextStateException).errorCode)
            val params = settings.copy(maxTokens = 8000)
            val planned = checkNotNull(source.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.HANDOFF, route,
                model = settings.model, params = params, meter = AppRequestMeter).handoff)
            val goal = checkNotNull(planned.projection.summaryTarget)
            val messages = compressionMessages(planned.projection.render(), buildCompressPrompt("", targetTokens = goal))
            val actual = AppRequestMeter.prepareCompressionStep(messages, params, route)
            assertEquals(8000, actual.step.params.maxTokens)
            assertEquals(16000, actual.budget.capacity!!.outputReserve)
            assertTrue(goal in 5000..6000 && "$goal tokens" in messages.last().toText())
            assertEquals(planned.inputTokens, actual.budget.inputTokens)
        }
    }

    @Test fun manualLossDoesNotApplyEvenALocalFallback() = runTest {
        val small = ContextHistory(listOf(UIMessage.user("first"), UIMessage.assistant("ok"), current), state)
        val error = runCatching { ContextManager(null) { _, _ -> "longer than the original" }.compact(small, 1, "") }.exceptionOrNull()
        assertEquals("INSUFFICIENT_GAIN", (error as ContextStateException).errorCode)
        assertTrue(small.state.checkpoints.isEmpty())
    }

    @Test fun onlyTheUnresolvedEvidenceReturnsToASummary() = runTest {
        val script = "LONG SCRIPT".repeat(2000)
        val evidence = "VERIFY ME".repeat(180)
        val shell = UIMessagePart.Tool("same", "workspace_shell", script,
            output = listOf(UIMessagePart.Text("LONG LOG".repeat(2000))), stepIndex = 1)
        val read = UIMessagePart.Tool("same", "inspect", "{}",
            output = listOf(UIMessagePart.Text(evidence)), stepIndex = 2)
        val reply = UIMessage.assistant("").copy(parts = listOf(shell, read, UIMessagePart.Text("答".repeat(2000))))
        val recent = UIMessage.assistant("").copy(parts = listOf(read.copy(toolCallId = "last", output = listOf(UIMessagePart.Text("recent")), stepIndex = 1)))
        val h = ContextHistory(listOf(UIMessage.user("task"), reply, UIMessage.user("other"), recent, current), state)
        val full = h.trimCandidates(h.trimStats(null)).filter { it.messageId == reply.id }
        assertEquals(2, full.size)
        val local = h.trimmed(full.map { it.copy(foldCall = it.partIndex == 0) }, manual = false)
        val window = ProtectionWindow(h, RequestBudget(8000, 12000, 1, Long.MAX_VALUE))
        val cut = checkNotNull(local.handoffPlan(window, explicit = true,
            range = HandoffRange.Messages(h.original.first().id, reply.id)))
        val payload = compressionMessages(cut.projection.render(), buildCompressPrompt("", targetTokens = cut.projection.summaryTarget))
        assertTrue(evidence in payload.toString())
        assertFalse(script in payload.toString() || "LONG LOG".repeat(100) in payload.toString())
        assertTrue(cut.estimatedTokens < 2700)
    }

    @Test fun samePassFoldIsNotSentOrCreditedAgain() = runTest {
        val script = "L".repeat(20000)
        val old = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.Tool("old", "workspace_shell", script,
            output = listOf(UIMessagePart.Text(script)), stepIndex = 1)))
        val recent = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.Tool("last", "inspect", "{}",
            output = listOf(UIMessagePart.Text("recent")), stepIndex = 1)))
        val history = source.copy(original = source.original.take(1) + old + source.original.drop(1).dropLast(1) + recent + current)
        val provider = ProviderSetting.OpenAI()
        val plan = history.planMaintenance(MaintenanceOrigin.AUTOMATIC, MaintenanceIntent.SMART, provider,
            model = settings.model, params = settings, meter = AppRequestMeter,
            budget = RequestBudget(40000, 100000, 1, Long.MAX_VALUE, reportedBase = 40000), remeasure = {
                val measured = StepRequest(ContextProjection(it).render().requestHistory(), settings).measure(provider, meter = AppRequestMeter)
                measured.copy(budget = measured.budget.copy(reportedBase = measured.budget.inputTokens))
            })
        assertTrue(plan.targets.single().foldCall)
        val cut = checkNotNull(plan.handoff)
        val messages = compressionMessages(cut.projection.render(), buildCompressPrompt("", targetTokens = cut.projection.summaryTarget))
        val outgoing = AppRequestMeter.prepareCompressionStep(messages, settings, provider)
        assertTrue(outgoing.step.params.tools.isEmpty())
        val payload = outgoing.step.messages.toString()
        assertFalse(script in payload)
        assertTrue("t:" in payload && "证".repeat(500) in payload)
        assertEquals(cut.inputTokens, outgoing.budget.inputTokens)
        assertTrue(cut.estimatedNetTokens in 17000..19000)
    }
}
