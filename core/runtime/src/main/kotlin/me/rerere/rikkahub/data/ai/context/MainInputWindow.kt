package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.core.TokenUsage
import kotlin.uuid.Uuid

/** Not a send limit. Adaptive mode has no preference, not a fabricated window-sized one. */
data class InputPreference(val tokens: Int, val percent: Int = 75) {
    init {
        require(tokens > 0 && percent in 1..100)
    }
}

class SampleScope(
    private val route: String,
    private val branch: List<Uuid>,
    private val excluded: Set<Uuid>,
    val preference: InputPreference?,
) {
    internal fun continues(previous: SampleScope) = route == previous.route && preference == previous.preference &&
        excluded == previous.excluded && branch.size >= previous.branch.size &&
        previous.branch.indices.all { branch[it] == previous.branch[it] }
}

enum class InputReport { SINGLE, MISSING, AGGREGATE, UNBOUND, LOW, INCONSISTENT }

data class MainInputSample(
    val stepId: Uuid?,
    val estimated: Int,
    val local: Int,
    val report: InputReport,
    val reported: Int?,
    val cacheRead: Int?,
    val change: InputComparison,
    val cacheWrite: Int? = null,
) {
    val measured get() = reported.takeIf { report == InputReport.SINGLE }
    val error get() = measured?.minus(estimated)
}

/** A sparse window can show its counts, not a persuasive percentage. */
data class PreferenceFeedback(
    val preference: InputPreference,
    val steps: Int,
    val measured: Int,
    val hits: Int,
    val estimatedHits: Int,
    val excess: Int,
    val consecutive: Int,
) {
    val measuredPercent get() = if (measured >= 4 && measured * 4 >= steps * 3) 100.0 * hits / measured else null
    val shortfall get() = measuredPercent?.let { (preference.percent - it).coerceAtLeast(0.0) }
}

/** A cache report describes the last request. Neither it nor matching tokens promise a future hit. */
data class PrefixReuse(
    val common: Int?,
    val possible: Int?,
    val estimate: Int?,
    val expired: Boolean?,
    val blockTokens: Int?,
)

class InputForecast internal constructor(
    val size: IntRange,
    val reuse: PrefixReuse,
    private val rates: RequestRates?,
) {
    val tier get() = rates?.tier?.exposure(size)
    private val cost = lazy { rates?.forecast(size, reuse.possible ?: size.last) }
    val inputCost by cost
    val evaluatedCost get() = if (cost.isInitialized()) cost.value else null
}

data class InputComparison(
    val baseline: InputForecast,
    val selected: InputForecast,
    val savedTokens: Int,
    val savedBytes: Long,
    val additionalRewrite: Int?,
    val growth: Int?,
    val feedback: PreferenceFeedback?,
    val deferred: String? = null,
)

/** One bounded, single-writer window per live session. No retained requests, paths, tool closures,
 * prices inferred from names, or attempt ledger. Only the most recent ordered prefix survives. */
class MainInputWindow {
    private var scope: SampleScope? = null
    private var prefix: InputPrefix? = null
    private var observedAt = 0L
    private val recent = ArrayDeque<MainInputSample>()
    val samples: List<MainInputSample> get() = recent.toList()
    val feedback get() = scope?.preference?.let { recent.feedback(it) }

    private fun List<MainInputSample>.feedback(preference: InputPreference): PreferenceFeedback {
        val limit = preference.tokens
        fun MainInputSample.over() = ((measured ?: estimated) - limit).coerceAtLeast(0)
        return PreferenceFeedback(preference, size, count { it.measured != null },
            count { it.measured?.let { n -> n <= limit } == true }, count { it.estimated <= limit },
            lastOrNull()?.over() ?: 0, asReversed().takeWhile { it.over() > 0 }.size)
    }

    /** Compare the two *already compiled* alternatives. Never rerun a projection for observation. */
    fun compare(
        current: SampleScope,
        baseline: RequestBudget,
        selected: RequestBudget,
        rates: RequestRates?,
        now: Long,
    ): InputComparison = outlook(current, rates, now).compare(baseline, selected)

    @Synchronized
    fun outlook(current: SampleScope, rates: RequestRates?, now: Long): InputOutlook {
        val comparable = scope?.let(current::continues) == true
        val prior = if (comparable) recent else emptyList()
        return InputOutlook(prior.toList(), prefix.takeIf { comparable }, observedAt, now,
            current.preference?.let { prior.feedback(it) }, rates)
    }

    /** Only an adopted main response calls this. Retry attempts and tool receipts are not steps. */
    @Synchronized
    fun complete(
        current: SampleScope,
        stepId: Uuid?,
        selected: RequestBudget,
        comparison: InputComparison,
        usage: TokenUsage?,
        bound: Boolean,
        now: Long,
    ): MainInputSample? {
        if (stepId != null && recent.any { it.stepId == stepId }) return null
        if (scope?.let(current::continues) != true) recent.clear()
        scope = current
        val input = usage?.reportedInput
        val report = usage.inputReport(selected.localTokens, selected.inputTokens, selected.newMedia, bound)
        val read = if (report == InputReport.SINGLE && input != null) {
            (usage.details?.cacheRead ?: usage.cachedTokens.takeIf { it > 0 })?.takeIf { it in 0..input }
        } else null
        val write = if (read != null && input != null) {
            usage.details?.cacheWrite?.takeIf { it in 0..(input - read) }
        } else null
        prefix = selected.prefix.takeIf { bound }
        observedAt = now
        if (recent.size == 20) recent.removeFirst()
        return MainInputSample(stepId, selected.inputTokens, selected.localTokens, report, input, read, comparison, write)
            .also(recent::addLast)
    }
}

/** Frozen before selection: neither alternative can claim a different cache age or feedback window. */
class InputOutlook internal constructor(
    /** Already bounded and scoped to comparable adopted steps; not a cross-route usage history. */
    val prior: List<MainInputSample>,
    private val previous: InputPrefix?,
    private val observedAt: Long,
    private val now: Long,
    val feedback: PreferenceFeedback?,
    val rates: RequestRates?,
) {
    // Unrounded end of the last compiled input. A calibration-key change, a missing
    // report or an incomplete cache block alone cannot identify a structural rewrite.
    internal val previousEnd get() = previous?.let { it.order.lastOrNull()?.through ?: it.schemaTokens }

    fun compare(baseline: RequestBudget, selected: RequestBudget): InputComparison {
        val last = prior.lastOrNull()
        val errors = prior.mapNotNull { it.error }
        val expired = previous?.cache?.lifetimeMillis?.let { now < observedAt || now - observedAt >= it }
        val block = previous?.cache?.blockTokens
        fun rounded(tokens: Int) = if (block == null) tokens else tokens / block * block
        fun forecast(budget: RequestBudget): InputForecast {
            val common = previous?.let { budget.prefix?.commonTokens(it) }
            // Age is diagnostic only. Neither elapsed time nor the last miss changes structure.
            val possible = common?.let(::rounded)
            val estimate = if (possible == 0) 0 else last?.cacheRead?.let { read -> possible?.coerceAtMost(rounded(read)) }
            val reuse = PrefixReuse(common, possible, estimate, expired, block)
            // A lost anchor is uncertainty, not a discount on a different request. Include both
            // the current send estimate and a proportional correction, never the old absolute gap.
            val scaled = if (baseline.localTokens > 0) {
                budget.localTokens.toLong() * baseline.inputTokens / baseline.localTokens
            } else budget.inputTokens.toLong()
            val low = minOf(scaled, budget.inputTokens.toLong()) + minOf(0, errors.minOrNull() ?: 0)
            val high = maxOf(scaled, budget.inputTokens.toLong()) + maxOf(0, errors.maxOrNull() ?: 0)
            val size = low.coerceAtLeast(0L).toInt()..high.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return InputForecast(size, reuse, rates)
        }
        val before = forecast(baseline)
        val after = if (baseline === selected) before else forecast(selected)
        val old = before.reuse.possible
        val new = after.reuse.possible
        // Today's unchanged size minus yesterday's *selected* size excludes today's cleanup.
        val growth = if (last != null && previous != null && baseline.prefix?.extends(previous) == true) {
            baseline.prefix.businessGrowth(previous, baseline.localTokens.toLong() - last.local)
        } else null
        return InputComparison(before, after, baseline.localTokens - selected.localTokens,
            baseline.bodyBytes - selected.bodyBytes, if (old != null && new != null) (old - new).coerceAtLeast(0) else null,
            growth, feedback)
    }
}
