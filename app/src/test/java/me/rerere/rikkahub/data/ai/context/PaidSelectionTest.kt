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

    @Test fun reviewEmergency() = runTest {
        val route = ContextBaselineWorkloads.defaultResponsesProvider()
        val log = UIMessagePart.Tool("recent", "workspace_read_file", "{}", listOf(UIMessagePart.Text("查".repeat(6000))), stepIndex = 1)
        val last = log.copy(toolCallId = "last", output = listOf(UIMessagePart.Text("latest")), stepIndex = 2)
        val reply = UIMessage.assistant("").copy(parts = listOf(log, last), committedPartCount = 2)
        val rows = listOf(UIMessage.user("past"), UIMessage.assistant("证".repeat(12000)), UIMessage.user("recent"),
            UIMessage.assistant("近".repeat(5000)), current, reply)
        val results = listOf(false to false, true to false, true to true).map { (allowed, cut) ->
            val history = ContextHistory(rows, state.copy(policy = state.policy.copy(keepRecentAgentSteps = 2, strictInputTokens = 20500, allowHandoff = allowed)))
            val events = mutableListOf<ResearchEvent>()
            val observer = ContextResearch({ true }, { events += it }, { error("lost record") })
            var calls = 0
            val result = runCatching {
                ContextManager(route, meter = AppRequestMeter) { _, _ ->
                    calls++
                    if (cut) throw ContextStateException("INCOMPLETE_HANDOFF", "length")
                    "摘".repeat(50)
                }.prepare(history, {}, research = observer) {
                    StepRequest(it.render().requestHistory(), settings).measure(route, meter = AppRequestMeter)
                }
            }
            val prepared = result.getOrNull()
            val record = checkNotNull(prepared?.record)
            println("emergency $allowed/$cut before=${record.before} local=${record.afterTrim} calls=$calls main=${record.after}")
            assertTrue(record.before > 20500 && record.after <= 20500 && record.afterTrim == record.after)
            assertTrue(events.filterIsInstance<ResearchEvent.Candidate>().none { it.summaryInput != null })
            prepared?.let { ContextBaselineWorkloads.captureWireBody(route, it.request) } to calls
        }
        assertNotNull(results.first().first)
        assertTrue(results.all { it == results.first() && it.second == 0 })
        assertTrue("证".repeat(1000) in results.first().first!!)
    }

    @Test fun reviewLongStage() = runTest {
        val prior = listOf(UIMessage.user("another stage"), UIMessage.assistant("字".repeat(1000)))
        val both = ContextHistory(prior + source.original, state).compacted(2, "calendar")
        for (size in listOf(200, 24500)) {
            val decisions = listOf("calendar", "archive").map { focus ->
                val h = both.copy(original = both.original.dropLast(1) + UIMessage.user(focus))
                var calls = 0
                val events = mutableListOf<ResearchEvent>()
                val research = ContextResearch({ true }, { events += it }, { error("missing record") })
                val result = ContextManager(null) { _, _ -> calls++; "archive" + "摘".repeat(size) }.prepare(h, {}, research = research) {
                    val req = StepRequest(it.render().requestHistory(), settings).measure(null, trackPrefix = true)
                    req.copy(budget = req.budget.copy(reportedBase = req.budget.inputTokens))
                }
                val review = events.filterIsInstance<ResearchEvent.Review>().single()
                val offer = events.filterIsInstance<ResearchEvent.Candidate>().single { it.summaryInput != null }
                println("stage $focus $size calls=$calls input=${offer.summaryInput} target=${offer.summaryOutput} $review final=${result.budget.inputTokens}")
                if (focus == "calendar") assertTrue(checkNotNull(review.expanded) > review.generated)
                if (size == 24500) assertTrue(result.request.messages.any { "证".repeat(1000) in it.toText() })
                assertEquals(1, calls)
                result.record?.result
            }
            assertEquals(List(2) { if (size == 200) "handoff" else "insufficient_gain" }, decisions)
        }
    }


    @Test fun sameEvidenceAcrossAgentAutomaticAndExplicitRetry() = runTest {
        val script = "command".repeat(800)
        val tool = UIMessagePart.Tool("old", "workspace_shell", script,
            output = listOf(UIMessagePart.Text("log".repeat(1800))), stepIndex = 1)
        val reply = UIMessage.assistant("").copy(parts = listOf(tool, UIMessagePart.Text("证".repeat(24000))))
        val recent = UIMessage.assistant("").copy(parts = listOf(tool.copy(toolCallId = "new", input = "{}",
            output = listOf(UIMessagePart.Text("latest"))), UIMessagePart.Text("近".repeat(5000))))
        val history = ContextHistory(listOf(UIMessage.user("old"), reply, UIMessage.user("recent"), recent, current), state)
        val target = history.trimCandidates(history.trimStats(null)).single { it.messageId == reply.id }
        var calls = 0
        val manager = ContextManager(null) { _, _ ->
            calls++
            if (calls == 1) error("returned incomplete result")
            "verified summary"
        }
        suspend fun prepare(h: ContextHistory, agent: AgentCompaction? = null) = manager.prepare(h, {}, agent = agent) {
            val step = StepRequest(it.render().requestHistory(), settings).measure(null)
            step.copy(budget = step.budget.copy(reportedBase = step.budget.inputTokens))
        }
        val first = prepare(history, AgentCompaction("review", "investigation"))
        assertEquals("handoff_failed", first.record?.result)
        val saved = history.copy(state = first.state.withRecord(checkNotNull(first.record)))
        for (fold in listOf(false, true)) {
            val changed = saved.trimmed(listOf(target.copy(foldCall = fold)), manual = true)
            assertEquals("same_source", prepare(changed).record?.result)
            val agent = prepare(changed, AgentCompaction("another reason", "another focus"))
            assertEquals("same_source", agent.record?.result)
            assertTrue(agent.request.messages.any { "no new evidence" in it.toText() })
        }
        assertEquals(1, calls)
        val explicit = manager.compact(saved, 1, "explicitly confirmed", range =
            HandoffRange.Messages(saved.original.first().id, reply.id))
        assertEquals(2, calls)
        assertEquals("verified summary", explicit.stages.single().handoff)
    }

    @Test fun failedReservationCannotDispatch() = runTest {
        var calls = 0
        val manager = ContextManager(null) { _, _ -> calls++; "result" }
        val failure = IllegalStateException("reservation not committed")
        val attempt = runCatching {
            manager.prepare(source, {}, agent = AgentCompaction("phase", "decision"), reserveHandoff = { throw failure }) {
                StepRequest(it.render(), settings).measure(null)
            }
        }
        assertSame(failure, attempt.exceptionOrNull())
        assertEquals(0, calls)
    }

}
