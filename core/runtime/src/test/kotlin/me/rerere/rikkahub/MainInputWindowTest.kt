package me.rerere.rikkahub

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenDetails
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.data.ai.context.CacheConditions
import me.rerere.rikkahub.data.ai.context.InputCosts
import me.rerere.rikkahub.data.ai.context.InputPreference
import me.rerere.rikkahub.data.ai.context.InputPrefix
import me.rerere.rikkahub.data.ai.context.InputReport
import me.rerere.rikkahub.data.ai.context.LongInputTier
import me.rerere.rikkahub.data.ai.context.MainInputWindow
import me.rerere.rikkahub.data.ai.context.PrefixBlock
import me.rerere.rikkahub.data.ai.context.RequestBudget
import me.rerere.rikkahub.data.ai.context.RequestRates
import me.rerere.rikkahub.data.ai.context.SampleScope
import me.rerere.rikkahub.data.ai.context.TierExposure
import me.rerere.rikkahub.data.ai.context.TierMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class MainInputWindowTest {
    private val window = MainInputWindow()
    private val branch = listOf(Uuid.random(), Uuid.random())
    private val scope = SampleScope("a", branch, emptySet(), InputPreference(272_000))
    private val rates = RequestRates(0.05, 1.25, 5.0, LongInputTier(272_000, 2.0, TierMode.WHOLE))
    private val prefix = InputPrefix("route", listOf("question"), emptyList(), order = listOf(
        PrefixBlock("head", MessageRole.SYSTEM, 20_123), PrefixBlock("body", MessageRole.USER, 240_123),
    ), cache = CacheConditions(lifetimeMillis = 10_000, blockTokens = 1000))
    private val budget = RequestBudget(270_000, 400_000, 999_999, Long.MAX_VALUE, prefix = prefix)

    private fun step(
        report: Int?, current: SampleScope = scope, bound: Boolean = true, id: Uuid = Uuid.random(),
        chosen: RequestBudget = budget, baseline: RequestBudget = chosen,
    ) = window.complete(current, id, chosen, window.compare(current, baseline, chosen, rates, 1L),
        report?.let { TokenUsage(it, 1) }, bound, 1L)

    @Test fun `only single reports count and estimates cannot fill a sparse window`() {
        val id = Uuid.random()
        step(272_000, id = id)
        assertNull(step(272_000, id = id))
        assertEquals(InputReport.MISSING, step(null)!!.report)
        assertEquals(InputReport.AGGREGATE, step(600_000)!!.report)
        assertEquals(InputReport.UNBOUND, step(10, bound = false)!!.report)
        val sparse = window.feedback!!
        assertEquals(1, sparse.hits)
        assertEquals(4, sparse.steps)
        assertEquals(1, sparse.measured)
        assertEquals(4, sparse.estimatedHits)
        assertNull(sparse.measuredPercent)
        assertNull(sparse.shortfall)
        repeat(15) { step(270_000) }
        repeat(6) { step(276_000) }
        val feedback = window.feedback!!
        assertEquals(20, feedback.steps)
        assertEquals(14, feedback.hits)
        assertEquals(6, feedback.consecutive)
        assertEquals(4000, feedback.excess)
        assertEquals(5.0, feedback.shortfall!!, 0.0)
    }

    @Test fun `an appended answer is comparable but changing sibling route preference or visibility resets the window`() {
        step(200_000)
        step(200_000, SampleScope("a", branch + Uuid.random(), emptySet(), InputPreference(272_000)))
        assertEquals(2, window.samples.size)
        val sibling = branch + Uuid.random()
        for (next in listOf(
            SampleScope("a", sibling, emptySet(), InputPreference(272_000)),
            SampleScope("b", sibling, emptySet(), InputPreference(272_000)),
            SampleScope("b", sibling, emptySet(), InputPreference(272_000, 95)),
            SampleScope("b", sibling, setOf(branch[0]), InputPreference(272_000, 95)),
            SampleScope("b", sibling, setOf(branch[0]), null),
        )) {
            assertNull(window.compare(next, budget, budget, null, 2L).baseline.reuse.common)
            step(220_000, next)
            assertEquals(1, window.samples.size)
        }
        assertNull(window.feedback)
    }

    @Test fun `losing calibration neither manufactures a gain nor discounts the entire replacement`() {
        val corrected = budget.copy(inputTokens = 380_000, costs = InputCosts(body = 270_000))
        val same = window.compare(scope, corrected, budget, rates, 1L)
        assertEquals(0, same.savedTokens)
        assertEquals(TierExposure.POSSIBLE, same.selected.tier)
        val discounted = corrected.copy(inputTokens = 90_000)
        val small = window.compare(scope, discounted, budget.copy(inputTokens = 30_000), rates, 1L)
        assertEquals(10_000..30_000, small.selected.size)
    }

    @Test fun `only incremental rewrite is attributed and maintenance never looks like negative business growth`() {
        val details = TokenDetails(273_000, 3000, 270_000, output = 1)
        window.complete(scope, Uuid.random(), budget, window.compare(scope, budget, budget, rates, 1L),
            TokenUsage(273_000, 1, details = details), true, 1L)
        val before = budget.copy(inputTokens = 300_000, costs = InputCosts(body = 280_000))
        val changed = prefix.copy(order = prefix.order.take(1) + PrefixBlock("summary", MessageRole.USER, 30_000))
        val after = budget.copy(inputTokens = 150_000, bodyBytes = 456_789, prefix = changed)
        val measured = step(155_000, chosen = after, baseline = before)!!
        with(measured.change) {
            assertEquals(10_000, growth)
            assertEquals(130_000, savedTokens)
            assertEquals(543_210L, savedBytes)
            assertEquals(220_000, additionalRewrite)
            assertEquals(20_000, selected.reuse.estimate)
            assertEquals(150_000..163_714, selected.size)
            assertEquals(TierExposure.ABOVE, baseline.tier)
            assertEquals(TierExposure.BELOW, selected.tier)
        }
        val natural = window.compare(scope, budget, after, rates, 2L)
        assertEquals(20_123, natural.baseline.reuse.common)
        assertEquals(0, natural.additionalRewrite)
        assertNull(natural.baseline.reuse.estimate)
        assertEquals(TierExposure.POSSIBLE, natural.baseline.tier)
        assertTrue(checkNotNull(natural.baseline.inputCost).run { high > low })
        val expired = window.compare(scope, budget, after, rates, 11_000L)
        assertEquals(true, expired.baseline.reuse.expired)
        assertEquals(0, expired.baseline.reuse.possible)
        assertNull(window.compare(scope, budget, after, null, 2L).selected.inputCost)
    }
}
