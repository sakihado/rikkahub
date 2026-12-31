package me.rerere.rikkahub

import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.ai.context.*
import me.rerere.rikkahub.data.model.ContextSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Production selector, only the compiler and safe projections are replaced. */
class MaintenanceSelectionTest {
    private val initial = RequestBudget(8400, 10000, 52000, 100000, reportedBase = 8400)
    private val policy = WorkloadPolicy
    private val id = Uuid.random()
    private val fact = MaterialFact(ContextSource(id, 0, "v2"), BatchKey(id, 1, -1), emptySet(),
        setOf(UseSignal.DUPLICATE), Presentation.ORIGINAL, true, null, true, null to null, true)
    private val change = MaterialChange(fact, Presentation.RESULT_REFERENCE)

    private inner class Offers(val measured: Int, val baseline: RequestBudget = initial) : MaintenanceCandidates {
        override val original = LocalOption(baseline)
        val group = TrimGroup(listOf(change), 3000, 512, MaterialUse.DUPLICATE, redundant = true, soft = false)
        var summaries = 0
        var projections = 0
        override suspend fun trims() = listOf(group)
        override suspend fun trim(base: LocalOption, groups: List<TrimGroup>): LocalOption {
            assertSame(original, base)
            assertEquals(listOf(group), groups)
            projections++
            return LocalOption(baseline.copy(inputTokens = measured), listOf(change))
        }
        override suspend fun omit(base: LocalOption, need: Long?) = error("no attachment grant")
        override suspend fun reuse(base: LocalOption, borrow: Boolean) = error("no stages")
        override suspend fun restore(base: LocalOption, room: Int): LocalOption? = null
        override suspend fun handoff(base: LocalOption, target: Int?, borrow: Boolean, closed: Boolean): HandoffOption {
            summaries++
            return HandoffOption(base, listOf(MaterialChange(fact, Presentation.COVERED)), 3000, 900, true, "source")
        }
        suspend fun run(mode: SelectionMode, previous: String? = null): Selection {
            val resources = ResourceSnapshot(baseline, mode, 7000, null, mode == SelectionMode.RECOVERY,
                lazyOf(emptyList()), false, true, false, false, false, previous)
            return policy.choose(policy.targets(resources), this)
        }
    }

    @Test fun `explicit history goals ignore missing usage and never borrow emergency protection`() = runTest {
        val idle = initial.copy(reportedBase = null, scope = MeasurementScope.IDLE_HISTORY)
        suspend fun Offers.decide(mode: SelectionMode, size: Int, previous: String? = null): Selection {
            val resources = ResourceSnapshot(idle, mode, 9000, size, false,
                lazy { error("no growth forecast") }, false, false, false, false, false, previous, directed = true)
            return policy.choose(policy.targets(resources), this)
        }
        val satisfied = Offers(8000, idle)
        val decision = satisfied.decide(SelectionMode.MANUAL, 8500)
        assertEquals(SelectionOutcome.UNCHANGED, decision.outcome)
        assertEquals("sufficient", decision.reason)
        assertEquals(0, satisfied.projections)
        assertEquals(0, satisfied.summaries)
        assertEquals(SelectionOutcome.LOCAL, Offers(5500, idle).decide(SelectionMode.MANUAL, 6000).outcome)
        assertEquals(SelectionOutcome.HANDOFF, Offers(8000, idle).decide(SelectionMode.MANUAL, 6000).outcome)
        assertEquals(SelectionOutcome.HANDOFF, Offers(8000, idle).decide(SelectionMode.MANUAL, 6000, "source").outcome)
        val trim = Offers(8000, idle)
        assertEquals(SelectionOutcome.LOCAL, trim.decide(SelectionMode.TRIM, 6000).outcome)
        assertEquals(0, trim.summaries)
    }

    @Test fun `measured local result rather than estimated savings determines whether to propose a handoff`() = runTest {
        val enough = Offers(5900)
        assertEquals(SelectionOutcome.LOCAL, enough.run(SelectionMode.AUTOMATIC).outcome)
        assertEquals(1, enough.projections)
        assertEquals(0, enough.summaries)
        val short = Offers(7800)
        val paid = short.run(SelectionMode.AUTOMATIC)
        assertEquals(SelectionOutcome.HANDOFF, paid.outcome)
        assertSame(paid.local, paid.handoff?.base)
        assertEquals(7800, paid.local.budget.localTokens)
        assertEquals("same_source", Offers(7800).run(SelectionMode.AUTOMATIC, "source").skipped)
    }

    @Test fun `manual agent and rejection have different permissions on identical material`() = runTest {
        val retry = Offers(8200)
        assertEquals(SelectionOutcome.LOCAL, retry.run(SelectionMode.RECOVERY).outcome)
        assertEquals(0, retry.summaries)
        val manual = Offers(8200)
        assertEquals(SelectionOutcome.LOCAL, manual.run(SelectionMode.TRIM).outcome)
        assertEquals(0, manual.summaries)
        assertEquals(SelectionOutcome.HANDOFF, Offers(8200).run(SelectionMode.HANDOFF, "source").outcome)
        assertEquals(SelectionOutcome.HANDOFF, Offers(8200).run(SelectionMode.MANUAL, "source").outcome)
        val agent = Offers(8200)
        assertEquals(SelectionOutcome.HANDOFF, agent.run(SelectionMode.AGENT).outcome)
        assertEquals(0, agent.projections)
        assertEquals("same_source", agent.run(SelectionMode.AGENT, "source").skipped)
        assertFalse(policy.acceptGenerated(SelectionMode.AUTOMATIC, initial, initial))
        assertFalse(policy.acceptGenerated(SelectionMode.AGENT, initial, initial))
        assertFalse(policy.acceptGenerated(SelectionMode.AGENT, initial, initial.copy(bodyLimit = 1)))
        assertFalse(policy.acceptGenerated(SelectionMode.MANUAL, initial, initial))
        assertFalse(policy.acceptGenerated(SelectionMode.HANDOFF, initial, initial))
        assertFalse(policy.acceptGenerated(SelectionMode.RECOVERY, initial, initial.copy(inputTokens = 100)))
    }

    @Test fun `a local estimate is not permission to pay and a losing remeasurement is discarded`() = runTest {
        val offers = Offers(8401, initial.copy(reportedBase = null))
        val decision = offers.run(SelectionMode.AUTOMATIC)
        assertEquals(SelectionOutcome.DEFERRED, decision.outcome)
        assertEquals("unverified_input", decision.deferred)
        assertSame(offers.original, decision.local)
        assertEquals(0, offers.summaries)
    }

    @Test fun `replace policies independently without weakening hard chat limits`() = runTest {
        val retained = InformationPolicy { MaterialUse.ACTIVE }
        val evidence = fact.signals
        assertEquals(MaterialUse.DUPLICATE, InformationPolicy.AGENT.assess(evidence))
        assertEquals(MaterialUse.ACTIVE, retained.assess(evidence))
        val alternative = object : ResourcePolicy {
            override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates) = Selection(offers.original)
            override fun acceptGenerated(mode: SelectionMode, base: RequestBudget, result: RequestBudget) =
                result.localTokens < base.localTokens
        }
        val offers = Offers(5900)
        val input = ResourceSnapshot(initial, SelectionMode.AUTOMATIC, 7000, null, false,
            lazyOf(emptyList()), false, true, false, false, false, null)
        assertSame(offers.original, alternative.choose(alternative.targets(input), offers).local)
        assertEquals(SelectionOutcome.LOCAL, policy.choose(policy.targets(input), offers).outcome)
        val bounded = initial.copy(inputLimit = 7168, capacity = InputCapacity(8192, WindowSource.USER, 40000, 1024, null))
        val smaller = bounded.copy(inputTokens = 8354)
        assertFalse(policy.acceptGenerated(SelectionMode.AUTOMATIC, bounded, smaller))
        val review = ResourceSnapshot(bounded, SelectionMode.AUTOMATIC, 0, null, false, lazyOf(emptyList()), false,
            true, false, false, false, null)
        assertTrue(alternative.reviewChat(review, bounded, smaller))
        assertFalse(alternative.reviewChat(review, bounded, smaller.copy(bodyLimit = 10)))
        assertFalse(alternative.reviewChat(review, bounded, smaller.copy(inputTokens = 41000)))
        assertTrue(alternative.considerPhase(-1, false, initial))
        assertFalse(policy.considerPhase(-1, false, initial))
        val old = Restoration(100, 0, 0, false)
        val recent = Restoration(100, 1, 0, false)
        val stage = Restoration(50, 2, 0, true)
        assertEquals(listOf(stage, recent), policy.restore(listOf(old, recent, stage), 150))
        assertTrue(alternative.restore(listOf(old, recent, stage), 150).isEmpty())
        assertEquals(evidence, fact.signals)
    }

    @Test fun `actual measurement can veto a retained group before handoff on every grant`() = runTest {
        for (grant in listOf(false, true)) for (water in listOf(7000, 0)) {
            // No preference: create real planning pressure, not an artificial user target.
            val budget = initial.copy(inputLimit = if (water == 0) 8500 else 10000)
            val offers = Offers(5900, budget)
            val late = change.copy(from = fact.copy(signals = emptySet(), carriesResult = true, batch = BatchKey(id, 2, -1)))
            val edge = TrimGroup(listOf(late), 1800, 500, MaterialUse.ORDINARY, false, false)
            val measured = mutableListOf<LocalOption>()
            val host = object : MaintenanceCandidates by offers {
                override suspend fun trims() = listOf(offers.group, edge)
                override suspend fun trim(base: LocalOption, groups: List<TrimGroup>): LocalOption {
                    assertSame(offers.original, base)
                    val size = if (groups.size == 1) 8300 else 6200
                    return LocalOption(budget.copy(inputTokens = size), groups.flatMap { it.changes }).also(measured::add)
                }
            }
            val input = ResourceSnapshot(budget, SelectionMode.AUTOMATIC, water, null, false,
                lazyOf(emptyList()), false, true, false, false, false, null, allowHandoff = grant)
            val choice = policy.choose(policy.targets(input), host)
            assertEquals(listOf(listOf(change), listOf(change, late)), measured.map { it.changes })
            assertSame(measured.last(), choice.local)
            assertEquals(0, offers.summaries)
        }
    }
}
