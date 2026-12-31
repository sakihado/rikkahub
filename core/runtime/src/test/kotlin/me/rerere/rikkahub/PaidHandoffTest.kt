package me.rerere.rikkahub

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.data.ai.context.*
import me.rerere.rikkahub.data.model.ContextSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

/** Same task and legal offers. The selector sees observations, never future events. */
class PaidHandoffTest {
    private val id = Uuid.random()
    private val rates = RequestRates(0.05, 1.25, 5.0, LongInputTier(272_000, 2.0, TierMode.WHOLE))
    private val log = MaterialFact(ContextSource(id, 0, "v"), BatchKey(id, 1, 0), emptySet(), setOf(UseSignal.DUPLICATE),
        Presentation.ORIGINAL, true, null, true, null to null, true)
    private val change = MaterialChange(log, Presentation.SHORT_RECORD)
    private val head = PrefixBlock("body", MessageRole.USER, 240_000)
    private val tail = PrefixBlock("logs", MessageRole.ASSISTANT, 272_000)
    private fun budget(n: Int, parts: List<PrefixBlock>) = RequestBudget(n, 400_000, 1, Long.MAX_VALUE,
        prefix = InputPrefix("route", listOf(n.toString()), emptyList(), order = parts, schemaTokens = 20_000),
        reportedBase = n, trend = InputTrend(growth = 4000))

    private suspend fun replay(percent: Int, stable: Boolean, long: Boolean = true, gain: Int = 24000): Boolean {
        val window = MainInputWindow()
        val scope = SampleScope("route", listOf(id), emptySet(), InputPreference(272000, percent))
        val previous = if (stable) listOf(head, tail) else listOf(head.copy(version = "older"), tail)
        repeat(12) { i ->
            val n = if (i == 0) 276000 else 272000
            val prior = budget(n, previous).copy(prefix = budget(n, previous).prefix!!.copy(boundaries = listOf("$i")))
            window.complete(scope, null, prior, window.compare(scope, prior, prior, rates, 0),
                TokenUsage(n, 10, cachedTokens = 272000), true, 0)
        }
        val start = budget(276000, listOf(head, tail))
        val local = LocalOption(budget(276000 - gain, listOf(head)), listOf(change))
        val offers = object : MaintenanceCandidates {
            override val original = LocalOption(start)
            override suspend fun trims() = listOf(TrimGroup(listOf(change), gain.toLong(), 1, MaterialUse.DUPLICATE, true, false))
            override suspend fun trim(base: LocalOption, groups: List<TrimGroup>) = local
            override suspend fun reuse(base: LocalOption, borrow: Boolean) = error("no stage")
            override suspend fun omit(base: LocalOption, need: Long?) = error("no grant")
            override suspend fun restore(base: LocalOption, room: Int): LocalOption? = null
            override suspend fun handoff(base: LocalOption, target: Int?, borrow: Boolean, closed: Boolean): HandoffOption {
                assertSame(local, base)
                return HandoffOption(base, emptyList(), 38000, 62000, true, "body", 50000, 12000, budget(214000, emptyList()).prefix)
            }
        }
        val snapshot = ResourceSnapshot(start, SelectionMode.AUTOMATIC, 272000, null, false,
            lazyOf(if (long) listOf(4000L, 4000L) else emptyList()), false, true, false, false, false, null,
            targetPercent = percent, outlook = window.outlook(scope, rates, 1))
        val result = WorkloadPolicy.choose(WorkloadPolicy.targets(snapshot), offers)
        assertSame(local, result.local)
        result.handoff?.let { assertSame(result.local, it.base) }
        return result.handoff != null
    }

    @Test fun actualCliffAndDispatchRecoveryCanJustifyTinyGain() {
        val window = MainInputWindow()
        val scope = SampleScope("route", listOf(id), emptySet(), InputPreference(272000, 95))
        val base = budget(272001, listOf(head))
        val result = budget(272000, listOf(head))
        fun review(quote: RequestRates?, limit: Int): Boolean {
            val input = ResourceSnapshot(base, SelectionMode.AUTOMATIC, 272000, null, false,
                lazyOf(emptyList()), false, true, false, false, false, null,
                targetPercent = 95, outlook = window.outlook(scope, quote, 1))
            return WorkloadPolicy.reviewChat(input, base.copy(inputLimit = limit), result.copy(inputLimit = limit))
        }
        assertEquals(false, review(null, 400000))
        assertEquals(false, review(rates, 271999))
        assertEquals(true, review(null, 272000))
        val observed = budget(240000, listOf(head))
        window.complete(scope, id, observed, window.compare(scope, observed, observed, rates, 0),
            TokenUsage(240000, 10, cachedTokens = 240000), true, 0)
        assertEquals(true, review(rates, 400000))
    }

    @Test fun same276k() = runTest {
        assertEquals(listOf(false, false, false, true, false, false), listOf(
            replay(75, true), replay(95, true), replay(75, false), replay(95, false),
            replay(95, false, long = false), replay(95, false, gain = 40000),
        ))
    }

    @Test fun unpricedRebuild() {
        val window = MainInputWindow()
        val scope = SampleScope("route", listOf(id), emptySet(), null)
        val original = budget(276000, listOf(head, tail))
        window.complete(scope, id, original, window.compare(scope, original, original, null, 0),
            TokenUsage(276000, 10, cachedTokens = 272000), true, 0)
        val outlook = window.outlook(scope, null, 1)
        fun accepts(base: RequestBudget, projected: RequestBudget): Boolean {
            val input = ResourceSnapshot(base, SelectionMode.AUTOMATIC, 270000, null, false,
                lazyOf(emptyList()), false, true, false, false, false, null, outlook = outlook)
            return WorkloadPolicy.reviewChat(input, base, projected)
        }
        val early = budget(272000, emptyList())
        val result = listOf(accepts(original, early), accepts(budget(276000, emptyList()), early),
            accepts(original, budget(32000, emptyList())))
        println("unknown-price review=$result")
        assertEquals(listOf(false, true, true), result)
    }

}
