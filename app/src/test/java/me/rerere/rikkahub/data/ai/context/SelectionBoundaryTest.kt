package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionBoundaryTest {
    private val params = TextGenerationParams(Model(contextLength = 128000))
    private fun read(id: String, step: Int) = UIMessagePart.Tool(id, "inspect", "{}",
        listOf(UIMessagePart.Text("source-$id".repeat(1024))), stepIndex = step)
    private val answer = UIMessage.assistant("").copy(parts = listOf(read("left", 1), read("right", 1), read("tail", 2)),
        committedPartCount = 3)
    private val history = ContextHistory(listOf(UIMessage.user("investigate"), answer),
        ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 1)))

    private class CapacityOnly : ResourcePolicy {
        override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
            val base = offers.original
            val groups = offers.trims()
            if (base.budget.localTokens <= base.budget.inputLimit / 100 || groups.isEmpty()) return Selection(base)
            return Selection(checkNotNull(offers.trim(base, groups)), reason = "capacity")
        }
    }

    private suspend fun prepare(resource: ResourcePolicy, information: InformationPolicy = InformationPolicy.AGENT) =
        ContextManager(null, information = information, policy = resource) { _, _ -> throw AssertionError("not authorized to pay") }
            .prepare(history, { throw it }) { StepRequest(it.render().requestHistory(), params).measure(null) }

    @Test fun `changing one policy at a time affects the actual compiled request and never the sources`() = runTest {
        val original = prepare(WorkloadPolicy)
        val local = prepare(CapacityOnly())
        assertTrue(local.budget.localTokens < original.budget.localTokens)
        assertEquals(setOf(0, 1), local.state.trimmed.map { it.partIndex }.toSet())
        assertEquals(answer.parts.last(), local.request.messages.last().parts.last())
        assertEquals("capacity", local.record?.reason)
        val retained = prepare(CapacityOnly(), InformationPolicy { MaterialUse.ACTIVE })
        assertEquals(original.request.messages, retained.request.messages)
        assertSame(history.state, retained.state)
        assertTrue(history.state.trimmed.isEmpty())
    }

    @Test fun `the local reference retains its exact compiled request even when unchanged`() = runTest {
        for (target in listOf(0, 1000)) {
            val current = history.copy(state = history.state.copy(policy = history.state.policy.copy(
                triggerTokens = target, allowHandoff = false)))
            suspend fun compile(source: ContextHistory) = StepRequest(
                ContextProjection(source).render().requestHistory(), params,
            ).measure(null)
            val initial = compile(current)
            val trials = mutableListOf<PreparedModelRequest>()
            val plan = current.planMaintenance(MaintenanceOrigin.AUTOMATIC, MaintenanceIntent.SMART, null,
                compiled = initial, params = params, model = params.model, remeasure = { compile(it).also(trials::add) })
            assertSame(if (target == 0) initial else trials.single(), plan.measured)
            assertEquals(if (target == 0) 0 else 2, plan.selection.local.changes.size)
            assertEquals(plan.selection.local.budget.localTokens, plan.measured!!.budget.localTokens)
            assertEquals(plan.candidate.state.trimmed.map { it.partIndex }, plan.targets.map { it.partIndex })
            if (target == 0) assertTrue(trials.isEmpty())
        }
    }

    @Test fun `a copied half group or a fabricated handoff never becomes an executable plan`() = runTest {
        val split = object : ResourcePolicy {
            override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
                val pair = offers.trims().single()
                assertEquals(2, pair.changes.size)
                val fake = TrimGroup(pair.changes.take(1), pair.savedTokens, pair.savedBytes, pair.priority, true, false)
                return Selection(checkNotNull(offers.trim(offers.original, listOf(fake))))
            }
        }
        assertTrue(runCatching { prepare(split) }.exceptionOrNull() is IllegalArgumentException)
        val bill = object : ResourcePolicy {
            override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
                val base = offers.original
                return Selection(base, HandoffOption(base, emptyList(), 8000, 1, true, "forged"))
            }
        }
        assertTrue(runCatching { prepare(bill) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(history.state.checkpoints.isEmpty())
    }

    @Test fun `attachment controls count originals even when a stage replaces the entire projected row`() {
        val image = UIMessagePart.Image("data:image/png;base64,AAAA")
        val first = UIMessage.user("evidence").copy(parts = listOf(image, UIMessagePart.Text("evidence")))
        val snapshot = ContextHistory(listOf(first, UIMessage.assistant("seen"), UIMessage.user("now")), history.state)
        val covered = snapshot.compacted(2, "notes")
        assertFalse(ContextProjection(covered).render().any { image in it.parts })
        assertEquals(AttachmentSummary(1, 0), covered.attachmentSummary())
        val excluded = snapshot.copy(state = snapshot.state.copy(excludedMessages = setOf(first.id)))
        assertEquals(AttachmentSummary(0, 0), excluded.attachmentSummary())
    }

    @Test fun `one referenced output keeps the original arguments and cannot authorize folding its sibling`() = runTest {
        val row = history.statusFor(answer.id)!!
        val partial = history.applyCommand(ContextCommand(answer.id, row.version, ContextAction.TRIM, 0), null)
        val current = partial.facts.fact(partial.units(answer.id)[0])
        assertEquals(Presentation.RESULT_REFERENCE, current.presentation)
        assertTrue(current.carriesArguments)
        assertTrue(current.previous?.manual == true)
        assertEquals(answer.getTools().first().input, partial.active.requestHistory().last().getTools().first().input)
        assertEquals(answer.getTools()[1], partial.active.requestHistory().last().getTools()[1])
        assertFalse(partial.statusFor(answer.id)!!.allows(ContextAction.TRIM, 0))
    }

    @Test fun `single command and manual plan agree when one sibling has a hard protection`() = runTest {
        val pin = ContextCommand(answer.id, history.statusFor(answer.id)!!.version, ContextAction.PIN_TOOL, 0)
        val pinned = history.applyCommand(pin, null)
        val row = pinned.statusFor(answer.id)!!
        val other = pinned.units(answer.id)[1]
        assertTrue(Protection.PARALLEL in pinned.facts.fact(other).protections)
        assertFalse(row.allows(ContextAction.TRIM, 1))
        assertTrue(runCatching { pinned.applyCommand(ContextCommand(answer.id, row.version, ContextAction.TRIM, 1), null) }.isFailure)
        assertTrue(pinned.manualTrim(null, 0).state.trimmed.isEmpty())
        assertTrue(runCatching { pinned.applyCommand(pin, null) }.isFailure)
    }

    @Test fun `only hard chat limits can preempt generated review and a failed summary is never adopted`() = runTest {
        val original = ContextHistory(listOf(UIMessage.user("old"), UIMessage.assistant("old material".repeat(600)),
            UIMessage.user("last"), UIMessage.assistant("recent"), UIMessage.user("question")), history.state)
        val model = Model(contextLength = 8192, providerInputLimit = 40000)
        val settings = TextGenerationParams(model)
        for (size in listOf(5000, 8354, 41000, 11763, -1)) {
            var called = 0
            var reviewed = 0
            val replace = object : ResourcePolicy {
                override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
                    val local = offers.original
                    return Selection(local, checkNotNull(offers.handoff(local, 5000, false, false)), reason = "test")
                }
                override fun acceptGenerated(mode: SelectionMode, base: RequestBudget, result: RequestBudget): Boolean {
                    reviewed++
                    return result.inputTokens < base.inputTokens
                }
            }
            val keepLast = object : InformationPolicy {
                override fun assess(signals: Set<UseSignal>) = MaterialUse.ORDINARY
                override fun retainRecent(retained: Int, tokens: Int, next: Int, allowance: Int) = retained == 0
            }
            val result = ContextManager(null, information = keepLast, policy = replace) { _, _ ->
                called++
                if (size < 0) error("offline")
                "generated"
            }.prepare(original, {}) { projection ->
                val count = if (projection.checkpoint == null) 11763 else size
                PreparedModelRequest(StepRequest(projection.render(), settings), RequestBudget(count, 7168, 0, Long.MAX_VALUE,
                    capacity = model.inputCapacity(), reportedBase = count))
            }
            assertEquals(1, called)
            assertEquals("review for $size", if (size in 1..40000) 1 else 0, reviewed)
            val adopted = size in 1 until 11763
            assertEquals(adopted, result.state.checkpoints.isNotEmpty())
            assertEquals(if (adopted) size else 11763, result.budget.localTokens)
            assertEquals(adopted, result.request.messages.any { "generated" in it.toText() })
        }
    }


    @Test fun `declining a legal batch differs from a protected row with no candidate`() = runTest {
        val decline = object : ResourcePolicy {
            override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
                offers.trims()
                return Selection(offers.original)
            }
        }
        suspend fun inspect(h: ContextHistory) = h.planMaintenance(MaintenanceOrigin.USER,
            MaintenanceIntent.TRIM_ONLY, null, policy = decline).trimAvailability
        assertEquals(TrimAvailability.NOT_SELECTED, inspect(history))
        val pinned = history.applyCommand(ContextCommand(answer.id, history.statusFor(answer.id)!!.version,
            ContextAction.PIN_TOOL, 0), null)
        assertEquals(TrimAvailability.NO_CANDIDATE, inspect(pinned))
    }

}
