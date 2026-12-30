package me.rerere.rikkahub

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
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
        prefix = InputPrefix("target", listOf(size.toString()), emptyList(), order = parts), reportedBase = size)

    private suspend fun select(
        keep: Int, rates: RequestRates?, natural: Boolean = false, expansion: Int = 25, preference: Int = 272_000,
    ): Selection {
        val window = MainInputWindow()
        val scope = SampleScope("target", listOf(id), emptySet(), InputPreference(preference))
        val prior = budget(inputs, 270_000)
        window.complete(scope, id, prior, window.compare(scope, prior, prior, rates, 1),
            TokenUsage(270_000, 10, cachedTokens = 270_000), true, 1)
        val parts = if (natural) listOf(common, PrefixBlock("new note", MessageRole.USER, 260_000)) else inputs
        val base = budget(parts, 273_000)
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
            allowHandoff = false, outlook = window.outlook(scope, rates, 2))
        return WorkloadPolicy.choose(WorkloadPolicy.targets(snapshot), offers)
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
        val wait = select(1, null, preference = 240_000)
        assertEquals("wait_batch", wait.deferred)
        val now = select(1, null, expansion = 10, preference = 240_000)
        assertEquals(SelectionOutcome.LOCAL, now.outcome)
        assertTrue(now.local.budget.inputTokens > 264_000 && now.local.budget.canSendChat)
    }
}
