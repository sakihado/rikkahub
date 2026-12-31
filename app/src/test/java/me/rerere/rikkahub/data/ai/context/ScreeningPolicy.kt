package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.core.TokenDetails

/** Alternatives, not features to turn on together. F and C are A's two resource controls. */
internal enum class Rule {
    F, C, TAIL, FIRST, EDGE,
    WAIT, SINGLE, LOSS, NET, PREDICT, RATE, ROLL, PACED,
    AVOID, ECON,
}

/** One instance per offline stream. Only the ROLL probe needs the order of past reports;
 * rates are the same injected fixture as in InputOutlook, never the post-hoc price. */
internal class ScreeningPolicy(
    private val rule: Rule,
    private val rates: RequestRates?,
    private val recent: () -> List<MainInputSample>,
) : ResourcePolicy by WorkloadPolicy {
    private var remainingStock: Long? = null
    var qualified = false
        private set
    var fallback: String? = null
        private set

    override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates) = screen(limits, offers) { it }

    suspend fun screen(
        limits: SelectionTargets, offers: MaintenanceCandidates, eligible: (List<TrimGroup>) -> List<TrimGroup>,
    ): Selection {
        qualified = false
        val input = limits.input
        val base = offers.original
        val now = base.budget
        val target = input.trigger
        val outlook = checkNotNull(input.outlook)
        val priorStock = remainingStock
        remainingStock = null
        // Only compare discretionary local cuts. Preserve the production handling of genuine
        // restoration demand (including exchanges), stages and capacity/recovery pressure.
        fallback = fallbackReason(limits, offers) ?: if (target <= 0) "adaptive" else null
        if (fallback != null) return WorkloadPolicy.choose(limits, offers)
        if (rule == Rule.F) return LocalStrategyReplay.Watermark.choose(limits, object : MaintenanceCandidates by offers {
            override suspend fun trims() = eligible(offers.trims())
        })
        check(rule != Rule.C)
        val over = now.inputTokens > target
        val tier = rates?.tier?.takeIf { (rule == Rule.AVOID || rule == Rule.ECON) &&
            it.mode == TierMode.WHOLE && it.multiplier > 1 && now.inputTokens > it.above }
        if (!over && tier == null && rule != Rule.PREDICT) return Selection(base)
        val all = offers.trims().filter { !it.soft && it.savedTokens > 0 }
        // Only this arm pays to inspect stock even below the watermark. One pool of compatible
        // offers, after references. A completed all-cut leaves zero; waiting leaves the pool.
        val stock = if (rule == Rule.PREDICT) all.sumOf { it.savedTokens } else 0L
        if (rule == Rule.PREDICT) remainingStock = stock
        if (all.isEmpty() || !over && tier == null) return Selection(base, reason = if (over) "protected_floor" else null)

        suspend fun cut(groups: List<TrimGroup>) = offers.trim(base, groups)?.takeIf {
            it.budget.fits && it.budget.localTokens < now.localTokens
        }
        val gap = now.inputTokens - target
        val chosen = when (rule) {
            Rule.TAIL -> {
                var need = gap.toLong()
                all.asReversed().takeWhile { group -> (need > 0).also { need -= group.savedTokens } }
            }
            Rule.FIRST, Rule.EDGE -> {
                val ordinary = all.filter { !it.redundant && it.priority == MaterialUse.ORDINARY }
                val exception = if (rule == Rule.FIRST) ordinary.firstOrNull() else ordinary.lastOrNull()
                val rest = all.filterNot { it === exception }
                if (rest.sumOf { it.savedTokens } >= gap) {
                    qualified = exception != null
                    rest
                } else all
            }
            else -> all
        }
        val feedback = checkNotNull(outlook.feedback)
        val growth by lazy { outlook.compare(now, now).growth }
        val mayWait = when (rule) {
            Rule.WAIT, Rule.SINGLE, Rule.RATE, Rule.ROLL, Rule.PACED, Rule.PREDICT, Rule.LOSS, Rule.NET -> {
                val extension = if (input.expansionPercent == 0) minOf(target / 10L, maxOf(256L, (growth ?: 0) * 2L))
                else target.toLong() * input.expansionPercent / 100
                feedback.consecutive == 0 && gap < extension
            }
            else -> false
        }
        fun waitOne() = Selection(base, reason = "preference", deferred = "wait_batch").also { qualified = true }
        if (mayWait) when (rule) {
            Rule.WAIT -> return waitOne()
            Rule.SINGLE -> if (all.size == 1) return waitOne()
            Rule.PREDICT -> {
                // A falling pool (e.g. activation) is a negative increment. The projection can
                // veto waiting; no predicted group can be selected or satisfy a send limit.
                val net = if (priorStock != null) growth?.minus(stock - priorStock) else null
                println("stock before=$stock last=$priorStock growth=$growth net=$net floor=${now.inputTokens - stock}")
                if (net == null || now.inputTokens - stock + net <= target) return waitOne()
            }
            Rule.RATE, Rule.ROLL, Rule.PACED -> {
                val ratio = if (rule == Rule.ROLL && feedback.steps == 20 && feedback.measured == 20) {
                    val staying = recent().takeLast(12)
                    100.0 * staying.count { checkNotNull(it.measured) <= target } / staying.size
                } else feedback.measuredPercent
                if ((rule != Rule.PACED || all.size == 1) && (ratio == null || ratio >= input.targetPercent)) return waitOne()
            }
            else -> Unit
        }
        var option = cut(chosen) ?: return Selection(base)
        if (chosen.size < all.size && option.budget.inputTokens > target && rule != Rule.TAIL) {
            option = cut(all) ?: return Selection(base)
        }
        val after = option.budget
        if (mayWait && (rule == Rule.LOSS || rule == Rule.NET)) {
            val loss = outlook.compare(now, after).additionalRewrite
            val gain = now.localTokens - after.localTokens
            if (loss != null) {
                val burden = if (rule == Rule.LOSS) loss else (loss - gain).coerceAtLeast(0)
                if (burden > gain) return waitOne()
            }
        }
        if (!over) {
            if (after.inputTokens > checkNotNull(tier).above) return Selection(base)
            if (rule == Rule.ECON) {
                // Same two compiled alternatives as AVOID. Estimate the complete input once;
                // do not add a second charge for lost prefix. A missing report is not a miss.
                val change = outlook.compare(now, after)
                fun charge(size: Int, reuse: PrefixReuse): Double? {
                    val read = if (feedback.steps == 0) 0 else reuse.estimate ?: return null
                    return rates.reported(TokenDetails(input = size, cacheRead = read, cacheWrite = size - read)).input?.high
                }
                val stay = charge(now.inputTokens, change.baseline.reuse)
                val act = charge(after.inputTokens, change.selected.reuse)
                println("tier ${now.inputTokens} -> ${after.inputTokens} expected=$stay/$act")
                if (act == null || stay == null || act >= stay) return Selection(base, reason = "price_tier", deferred = "rewrite_cost")
            }
            return Selection(option, reason = "price_tier")
        }
        if (rule == Rule.PREDICT) remainingStock = 0L
        return Selection(option, reason = "preference")
    }
}

internal suspend fun fallbackReason(limits: SelectionTargets, offers: MaintenanceCandidates): String? {
    val input = limits.input
    val base = offers.original
    return when {
        input.mode != SelectionMode.AUTOMATIC || input.rejected -> "recovery"
        input.allowHandoff -> "handoff"
        input.canReuse -> "stage"
        !base.budget.fits || limits.remaining(base.budget) < 0 -> "capacity"
        input.canRestore && offers.restore(base, 0) != null -> "restore"
        else -> null
    }
}
