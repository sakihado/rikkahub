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
import me.rerere.rikkahub.data.ai.context.forChat
import me.rerere.rikkahub.data.ai.context.forRewriteOf
import me.rerere.rikkahub.data.ai.context.observation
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
        assertEquals(natural.baseline.reuse.possible, expired.baseline.reuse.possible)
        assertNull(window.compare(scope, budget, after, null, 2L).selected.inputCost)
    }

    @Test fun `partial counters constrain total but a complete partition must close in both directions`() {
        fun raw(n: Int) = budget.copy(inputTokens = n, costs = InputCosts(body = n.toLong()))
        val start = raw(23_155)
        val full = TokenDetails(input = 21_000, cacheRead = 17_000, cacheWrite = 3000, uncached = 1000)
        val partial = TokenDetails(input = 21_000)
        fun observe(details: TokenDetails, valid: Boolean, priced: Boolean) {
            val usage = TokenUsage(21_000, 2, details = details)
            val change = window.compare(scope, start, start, rates, 0)
            val sample = checkNotNull(window.complete(scope, null, start, change, usage, true, 0))
            val next = raw(26_282).forChat(25_000, start.observation(usage))
            assertEquals(if (valid) InputReport.SINGLE else InputReport.INCONSISTENT, sample.report)
            assertEquals(details.input.takeIf { valid }, sample.measured)
            assertEquals(details.cacheRead.takeIf { valid }, sample.cacheRead)
            assertEquals(details.cacheWrite.takeIf { valid && details.cacheRead != null }, sample.cacheWrite)
            assertEquals(sample.measured, next.reportedBase)
            assertEquals(valid, next.canSendChat)
            assertEquals(priced, rates.reported(details).input != null)
            if (!valid) {
                assertNull(usage.cacheHitRate)
                assertEquals(26_282, next.inputTokens)
                assertEquals(0, next.trend.cacheRead)
                val corrected = raw(27_282).forChat(null, next.observation(TokenUsage(26_000, 2)))
                assertEquals(26_000, corrected.reportedBase)
                assertEquals(27_000, corrected.inputTokens)
            }
        }
        observe(partial, true, false)
        observe(partial.copy(cacheRead = 0), true, false)
        observe(partial.copy(cacheRead = 17_000), true, false)
        observe(partial.copy(uncached = 700), true, false)
        observe(full.copy(uncached = null), true, true)
        // Same amounts as a legitimate partial, but the omitted component is known malformed.
        for (field in listOf(TokenDetails.InputIssue.UNCACHED, TokenDetails.InputIssue.READ, TokenDetails.InputIssue.WRITE)) {
            observe(full.copy(inputIssues = setOf(field)), false, false)
        }
        observe(full.copy(uncached = 999), false, false)
        observe(full.copy(uncached = 1001), false, false)
        observe(full.copy(cacheWrite = Int.MAX_VALUE), false, false)
        observe(full, true, true)
        assertEquals(6, window.feedback!!.measured)
    }

    @Test fun `a partial bill cannot open a strict limit or veto a later correction`() {
        fun raw(n: Int) = budget.copy(inputTokens = n, costs = InputCosts(body = n.toLong()))
        val start = raw(260_000)
        fun append(input: Int) = raw(264_000).forChat(250_000, start.observation(TokenUsage(input, 1)))
        assertEquals(284_000, append(280_000).inputTokens)
        val lower = append(230_000)
        assertEquals(234_000, lower.inputTokens)
        assertEquals(132_000, raw(132_000).forRewriteOf(lower).inputTokens)
        assertEquals(142_000, raw(132_000).forRewriteOf(append(280_000)).inputTokens)
        val low = append(4_000)
        val corrected = raw(268_000).forChat(null, low.observation(TokenUsage(264_000, 1)))
        assertEquals(listOf(264_000, false, 268_000), listOf(low.inputTokens, low.canSendChat, corrected.inputTokens))
        assertNull(low.reportedBase)
        val stale = raw(264_000).copy(inputTokens = 8_000)
        assertEquals(264_000, raw(268_000).forChat(null, stale.observation(TokenUsage(264_000, 1))).reportedBase)
    }

    @Test fun `age never erases actual prefix damage and a different protocol is unknown`() {
        val head = PrefixBlock("head", MessageRole.SYSTEM, 20_000)
        val base = budget.copy(prefix = prefix.copy(cache = CacheConditions(300_000),
            order = listOf(head, PrefixBlock("old", MessageRole.USER, 260_000))))
        val cut = budget.copy(prefix = prefix.copy(order = listOf(head)))
        window.complete(scope, Uuid.random(), base, window.compare(scope, base, base, rates, 1),
            TokenUsage(270_000, 1, cachedTokens = 250_000), true, 1L)
        for (age in listOf(299_999L, 300_000L, 3_600_000L)) {
            with(window.compare(scope, base, cut, rates, 1 + age)) {
                assertEquals(240_000, additionalRewrite)
                assertEquals(250_000, baseline.reuse.estimate)
                assertEquals(20_000, selected.reuse.estimate)
            }
        }
        assertNull(window.compare(scope, base, cut.copy(prefix = prefix.copy(protocol = "other")), rates, 2).additionalRewrite)
    }

    @Test fun `missing contradictory low and unbound reports never contribute measured hits or cache`() {
        val local = budget.copy(costs = InputCosts(body = 270_000))
        val full = TokenUsage(270_000, 1, details = TokenDetails(input = 270_000, cacheRead = 260_000))
        for ((bill, status) in listOf(
            full.copy(partial = true) to InputReport.MISSING,
            full.copy(details = TokenDetails(cacheRead = 260_000)) to InputReport.MISSING,
            full.copy(details = TokenDetails(input = 270_000, cacheRead = 270_001)) to InputReport.INCONSISTENT,
            TokenUsage(4000, 1, 3900) to InputReport.LOW,
            full to InputReport.UNBOUND,
        )) {
            val bound = status != InputReport.UNBOUND
            val sample = window.complete(scope, null, local, window.compare(scope, local, local, null, 1), bill, bound, 1)!!
            assertEquals(status, sample.report)
            assertNull(sample.cacheRead)
            val next = local.forChat(null, local.observation(bill.takeIf { bound }))
            assertNull(next.reportedBase)
            assertEquals(270_000, next.inputTokens)
            assertEquals(0, next.trend.cacheRead)
        }
        assertEquals(0, window.feedback!!.measured)
    }
}
