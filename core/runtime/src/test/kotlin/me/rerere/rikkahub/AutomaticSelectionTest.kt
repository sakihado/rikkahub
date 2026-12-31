package me.rerere.rikkahub

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.TokenDetails
import me.rerere.rikkahub.data.ai.context.*
import me.rerere.rikkahub.data.model.ContextSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** One prior real cache observation. Only the measured position of the change or the price differs. */
class AutomaticSelectionTest {
    private val id = Uuid.random()
    private val fact = MaterialFact(ContextSource(id, 0, "v"), BatchKey(id, 1, 0), emptySet(), emptySet(),
        Presentation.ORIGINAL, true, null, true, null to null, true)
    private val change = MaterialChange(fact, Presentation.SHORT_RECORD)
    private val group = TrimGroup(listOf(change), 2000, 8000, MaterialUse.ORDINARY, false, false)
    private val common = PrefixBlock("head", MessageRole.SYSTEM, 20_000)
    private val inputs = listOf(common, PrefixBlock("body", MessageRole.USER, 260_000),
        PrefixBlock("logs", MessageRole.ASSISTANT, 267_000), PrefixBlock("tail", MessageRole.ASSISTANT, 270_000))
    private fun budget(parts: List<PrefixBlock>, size: Int) = RequestBudget(size, 400_000, 1, Long.MAX_VALUE,
        prefix = InputPrefix("target", listOf(size.toString()), emptyList(), order = parts, cache = CacheConditions(300_000)), reportedBase = size)

    private suspend fun select(
        keep: Int, rates: RequestRates?, natural: Boolean = false, expansion: Int = 25, preference: Int = 272_000,
        age: Long = 1, continuing: Boolean = false,
    ): Selection {
        val window = MainInputWindow()
        val scope = SampleScope("target", listOf(id), emptySet(), InputPreference(preference))
        val size = if (continuing) 239_000 else 270_000
        val prior = budget(inputs, size)
        val usage = TokenUsage(size, 10, cachedTokens = size)
        val before = if (continuing) {
            val start = budget(inputs + PrefixBlock("old", MessageRole.ASSISTANT, 275_000), size + 5000)
            window.complete(scope, null, start, window.compare(scope, start, start, rates, 0), usage, true, 0)
            start
        } else prior
        window.complete(scope, id, prior, window.compare(scope, before, prior, rates, 1), usage, true, 1)
        val parts = if (natural) listOf(common, PrefixBlock("new note", MessageRole.USER, 260_000)) else inputs
        val appended = budget(parts, 273_000)
        val base = if (continuing) appended.copy(prefix = prior.prefix?.copy(boundaries = listOf(size.toString(), "next"))) else appended
        val offers = object : MaintenanceCandidates {
            override val original = LocalOption(base)
            override suspend fun trims() = listOf(group)
            override suspend fun trim(base: LocalOption, groups: List<TrimGroup>): LocalOption {
                assertEquals(listOf(group), groups)
                return LocalOption(budget(parts.take(keep), 271_000), listOf(change))
            }
            override suspend fun reuse(base: LocalOption, borrow: Boolean) = error("no stage")
            override suspend fun omit(base: LocalOption, need: Long?) = error("no grant")
            override suspend fun restore(base: LocalOption, room: Int): LocalOption? = null
            override suspend fun handoff(base: LocalOption, target: Int?, borrow: Boolean, closed: Boolean) = error("local only")
        }
        val snapshot = ResourceSnapshot(base, SelectionMode.AUTOMATIC, preference, null, false,
            lazyOf(emptyList()), false, true, false, false, false, null, expansionPercent = expansion,
            allowHandoff = false, outlook = window.outlook(scope, rates, age + 1))
        return WorkloadPolicy.choose(WorkloadPolicy.targets(snapshot), offers)
    }

    private val whole = RequestRates(0.05, 1.25, tier = LongInputTier(272_000, 2.0, TierMode.WHOLE))

    // The host offers two complete groups with equal payload. The earlier group can be
    // marked without changing the untouched wire, forecast window or available suffix.
    private suspend fun choices(
        size: Int, preference: Int, rates: RequestRates?, error: Int = 0, growth: Int = 0,
        early: MaterialUse? = null, warm: Boolean = true, misses: Int = 0, maxBytes: Long = 5_000_000,
        written: Int? = null, age: Long = 1,
    ): Pair<Selection, List<PathEstimate>> {
        val window = MainInputWindow()
        val scope = SampleScope("target", listOf(id), emptySet(), preference.takeIf { it > 0 }?.let { InputPreference(it) })
        val parts = listOf(common, PrefixBlock("history", MessageRole.USER, 255_000),
            PrefixBlock("activity", MessageRole.ASSISTANT, 268_000))
        fun report(read: Int) {
            val prior = budget(parts, 268_000)
            val usage = TokenUsage(268_000 + error, 10, details = TokenDetails(input = 268_000 + error, cacheRead = read, cacheWrite = written))
            window.complete(scope, null, prior, window.compare(scope, prior, prior, rates, 1), usage, true, 1)
        }
        if (warm) report(268_000)
        repeat(misses) { report(0) }
        val base = budget(parts, size).copy(trend = InputTrend(growth = growth), bodyLimit = maxBytes)
        val paths = mutableListOf<PathEstimate>()
        val late = TrimGroup(listOf(change), 12_000, 48_000, MaterialUse.ORDINARY, false, false)
        val first = early?.let {
            val signal = UseSignal.valueOf(it.name)
            val marked = change.copy(from = fact.copy(signals = setOf(signal)))
            TrimGroup(listOf(marked), 12_000, 48_000, it, true, false)
        }
        val offers = object : MaintenanceCandidates {
            override val original = LocalOption(base)
            override val observer = object : PolicyObserver {
                override fun compared(kind: Comparison, accepted: Boolean, gain: Long?, cost: Long?, rewrite: Int?, horizon: Int?) {}
                override fun evaluated(candidate: Comparison, selected: Boolean, path: PathEstimate) { paths += path }
            }
            override suspend fun trims() = listOfNotNull(first, late)
            override suspend fun trim(base: LocalOption, groups: List<TrimGroup>): LocalOption {
                val through = if (first in groups) 1 else 2
                return LocalOption(budget(parts.take(through), size - groups.size * 12_000), groups.flatMap { it.changes })
            }
            override suspend fun reuse(base: LocalOption, borrow: Boolean) = error("no stage")
            override suspend fun omit(base: LocalOption, need: Long?) = error("no grant")
            override suspend fun restore(base: LocalOption, room: Int): LocalOption? = null
            override suspend fun handoff(base: LocalOption, target: Int?, borrow: Boolean, closed: Boolean) = error("local only")
        }
        val snapshot = ResourceSnapshot(base, SelectionMode.AUTOMATIC, preference, null, false,
            lazyOf(listOf(100L, 100L)), false, true, false, false, false, null, allowHandoff = false,
            outlook = window.outlook(scope, rates, age + 1), canRestore = false)
        return WorkloadPolicy.choose(WorkloadPolicy.targets(snapshot), offers) to paths
    }

    @Test fun `an uncertain whole tier cliff competes even under adaptive or a much higher preference`() = runTest {
        for (preference in listOf(0, 300_000)) {
            val (selection, paths) = choices(271_668, preference, whole, error = 1500, growth = 3500)
            assertEquals(TierExposure.POSSIBLE, paths.first().tier)
            assertEquals(SelectionOutcome.LOCAL, selection.outcome)
            assertEquals("price_tier", selection.reason)
            assertEquals(TierExposure.BELOW, paths.last().tier)
            assertEquals(SelectionOutcome.LOCAL, choices(271_668, preference, whole, error = 1500).first.outcome)
            assertEquals(SelectionOutcome.UNCHANGED, choices(272_000, preference, whole).first.outcome)
            // Prospective crossing must be compared even when the point estimate is below the cliff.
            assertEquals(SelectionOutcome.LOCAL, choices(270_168, preference, whole, growth = 3500).first.outcome)
            val excess = RequestRates(0.05, 1.25, tier = LongInputTier(272_000, 2.0, TierMode.EXCESS))
            for (quote in listOf(null, excess)) {
                assertEquals(SelectionOutcome.UNCHANGED, choices(271_668, preference, quote, 1500, 3500).first.outcome)
            }
        }
    }

    @Test fun `a redundant head never crowds out a cheap suffix avoiding the same pressure`() = runTest {
        for (kind in listOf(MaterialUse.PROCESSED, MaterialUse.DUPLICATE)) {
            for (quote in listOf(whole, null)) {
                val (chosen, paths) = choices(276_900, 272_000, quote, early = kind)
                assertTrue(paths.map { it.rewrite }.toString(), paths.any { it.rewrite == 13_000 })
                assertTrue(paths.any { it.rewrite == 248_000 })
                assertEquals(listOf(change), chosen.local.changes)
                assertEquals(264_900, chosen.local.budget.inputTokens)
                assertTrue(paths.size <= 4)
                // A disabled body limit must not underflow when accumulating suffix savings.
                val uncapped = choices(276_900, 272_000, quote, early = kind, maxBytes = Long.MAX_VALUE)
                assertEquals(chosen.local.changes, uncapped.first.local.changes)
            }
        }
    }

    @Test fun `a single explicit miss is not eight misses but cannot manufacture an immediate hit`() = runTest {
        val rates = RequestRates(0.05, 1.25)
        fun List<PathEstimate>.baseline() = first { it.input == 276_900 }
        val cold = choices(276_900, 272_000, rates, warm = false, misses = 1).second.baseline()
        val after = choices(276_900, 272_000, rates, misses = 1).second.baseline()
        val write = choices(276_900, 272_000, rates, warm = false, misses = 1, written = 268_000).second.baseline()
        assertEquals(0, write.reusable)
        assertEquals(after.cost, write.cost)
        val invalid = choices(276_900, 272_000, rates, warm = false, misses = 1, written = 300_000).second.baseline()
        assertEquals(null, invalid.reusable)
        assertEquals(null, invalid.cost) // an inconsistent report is not an explicit miss
        assertEquals(0, after.reusable)
        assertEquals(cold.cost, choices(276_900, 272_000, rates, misses = 2).second.baseline().cost)
        assertTrue(checkNotNull(after.cost) < checkNotNull(cold.cost))
        assertTrue(checkNotNull(after.cost) >= 276_900 * 1.25)
    }

    @Test fun `expiry changes neither first nor subsequent projections or the actual choice`() = runTest {
        val rates = RequestRates(cacheRead = 0.05)
        for (misses in 0..1) {
            val (action, paths) = choices(276_900, 272_000, rates, misses = misses, age = 299_999)
            for (age in listOf(300_000L, 3_600_000L)) {
                val (next, later) = choices(276_900, 272_000, rates, misses = misses, age = age)
                assertEquals(action.outcome, next.outcome)
                assertEquals(paths.map { it.cost }, later.map { it.cost })
                assertEquals(paths.map { it.rewrite }, later.map { it.rewrite })
                assertEquals("rewrite_cost", select(1, rates, age = age).deferred)
                assertEquals(SelectionOutcome.LOCAL, select(1, rates, natural = true, age = age).outcome)
            }
        }
    }

    @Test fun `a small premium buys compliance but a full rebuild does not and natural loss is not charged twice`() = runTest {
        val rates = RequestRates(cacheRead = 0.05)
        assertEquals(SelectionOutcome.LOCAL, select(3, rates).outcome)
        assertEquals("rewrite_cost", select(1, rates).deferred)
        assertEquals(SelectionOutcome.LOCAL, select(1, rates, natural = true).outcome)
    }

    @Test fun `two thousand tokens avoid a whole tier but not the cost of rebuilding for marginal excess`() = runTest {
        fun price(mode: TierMode) = RequestRates(cacheRead = 0.05, tier = LongInputTier(272_000, 2.0, mode))
        assertEquals(SelectionOutcome.UNCHANGED, select(2, price(TierMode.EXCESS), preference = 300_000).outcome)
        val avoid = select(2, price(TierMode.WHOLE), preference = 300_000)
        assertEquals("price_tier", avoid.reason)
        assertEquals(271_000, avoid.local.budget.inputTokens)
        assertEquals("rewrite_cost", select(2, price(TierMode.EXCESS)).deferred)
    }

    @Test fun `expansion stops waiting but neither preference nor temporary expansion blocks dispatch`() = runTest {
        // An isolated opportunity is not evidence of continuing turnover.
        assertEquals(SelectionOutcome.LOCAL, select(1, null, preference = 240_000).outcome)
        val wait = select(1, null, preference = 240_000, continuing = true)
        assertEquals("wait_batch", wait.deferred)
        val now = select(1, null, expansion = 10, preference = 240_000, continuing = true)
        assertEquals(SelectionOutcome.LOCAL, now.outcome)
        assertTrue(now.local.budget.inputTokens > 264_000 && now.local.budget.canSendChat)
    }
}
