package me.rerere.rikkahub.data.ai.context

/** A single observation window and price model for the local and independent paid decisions. */
internal class CarryForecast(private val input: ResourceSnapshot) {
    private val baseline = input.baseline
    private val outlook = input.outlook
    private val rates = outlook?.rates
    val initial = outlook?.compare(baseline, baseline)
    val samples = outlook?.prior.orEmpty()
    private val increments = (samples.takeLast(7).mapNotNull { it.change.growth } + listOfNotNull(initial?.growth)).sorted()
    // Median business growth sizes a batch; the decaying peak and positive error still limit runway.
    val growth = increments.getOrNull(increments.size / 2) ?: baseline.trend.growth
    private val horizon = if (input.running.size > 1 || increments.count { it > 0 } >= 3) 8 else 2
    val preferred = input.trigger.takeIf { it > 0 }
    // Don't repeatedly spend a full premium after each rewrite. Debit observed *additional*
    // prefix loss, not the whole previous prefix or the cost of natural invalidation.
    val premium = run {
        val recent = samples.takeLast(horizon)
        val carried = recent.sumOf { it.estimated.toLong() }
        val rebuilt = recent.sumOf { it.change.additionalRewrite?.toLong() ?: 0L }
        if (carried == 0L) 0.10 else (0.10 - rebuilt.toDouble() / carried).coerceAtLeast(0.0)
    }
    private val subsequentReuse = when {
        (initial?.baseline?.reuse?.estimate ?: 0) > 0 -> Int.MAX_VALUE
        initial?.baseline?.reuse?.possible == null -> 0
        // A confirmed creation or the hit immediately before a miss is evidence only
        // for subsequent appends. Missing reports and cold starts without either are not.
        samples.lastOrNull()?.cacheRead == 0 -> samples.last().cacheWrite?.takeIf { it > 0 }
            ?: samples.getOrNull(samples.lastIndex - 1)?.cacheRead ?: 0
        else -> 0
    }

    fun path(tokens: Int, reuse: Int?, rewrite: Int?, tier: TierExposure?, reads: Double, waiting: Int? = null): PathEstimate {
        var hits = 0
        var previous = 0
        var total: Double? = if (rates != null && reuse != null) 0.0 else null
        for (step in 0 until horizon) {
            val size = (tokens + step.toLong() * growth).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (preferred != null && size <= preferred) hits++
            // The first request pays for its own rewrite. A miss on one attempt does not
            // imply all subsequent append-only requests must rebuild that same prefix.
            total = total?.let { sum ->
                val read = if (step == 0) checkNotNull(reuse) else minOf(previous, subsequentReuse)
                rates?.projected(size, read)?.let { sum + it }
            }
            previous = size
        }
        return PathEstimate(tokens, growth, horizon, hits.takeIf { preferred != null }, rewrite, tier,
            total?.let { it * (1 + reads / horizon) }, reads, reuse, waiting, premium)
    }

    private fun retainedHits(): Pair<Int, Int> {
        val retained = samples.takeLast(20 - horizon)
        return retained.count { (it.measured ?: it.estimated) <= input.trigger } to retained.size
    }

    private fun shortfall(path: PathEstimate): Int {
        val hits = path.hits ?: return 0
        val (prior, count) = retainedHits()
        return ((count + horizon) * input.targetPercent - (prior + hits) * 100).coerceAtLeast(0)
    }

    private fun carry(budget: RequestBudget, extraRead: Double = 0.0): PathEstimate {
        val compared = outlook?.compare(baseline, budget)
        return path(budget.inputTokens, compared?.selected?.reuse?.estimate, compared?.additionalRewrite,
            compared?.selected?.tier, extraRead)
    }

    private fun advances(base: PathEstimate, next: PathEstimate, gain: Long, fee: Double, early: Boolean): Boolean {
        if (gain <= 0 || base.cost == null || next.cost == null) return false
        val total = next.cost + fee
        // A genuine cliff can outweigh a very small change. A few tokens alone cannot.
        if (total < base.cost * 0.95) return true
        if (gain < MIN_GAIN || total > base.cost * (1 + premium)) return false
        return !early || shortfall(next) < shortfall(base)
    }

    /** The unchanged portion of yesterday's prefix is an upper bound. Only count material
     * still on the wire, relative to what this local choice would already need to rebuild. */
    private fun extraRebuild(local: RequestBudget, next: RequestBudget): Long? {
        val compared = outlook?.compare(local, next) ?: return null
        val old = compared.baseline.reuse.possible ?: return null
        val new = compared.selected.reuse.possible ?: return null
        val before = (local.localTokens - old).coerceAtLeast(0)
        val after = (next.localTokens - new).coerceAtLeast(0)
        return (after - before).coerceAtLeast(0).toLong()
    }

    /** Review the actual compiled replacement. A charge already incurred is not a reason to adopt or reject it. */
    fun review(base: RequestBudget, result: RequestBudget): Boolean {
        if (!base.canSendChat) return result.canSendChat
        if (!result.fits || !result.improves(base)) return false
        val gain = base.localTokens.toLong() - result.localTokens
        val before = carry(base)
        val after = carry(result, STAGE_READ_RISK)
        return if (before.cost != null && after.cost != null) advances(before, after, gain, 0.0, false)
        else gain >= MIN_GAIN && gain * minOf(3, horizon) > (extraRebuild(base, result) ?: 0L)
    }

    private fun worthwhile(offer: HandoffOption, local: PathEstimate, early: Boolean, observer: PolicyObserver?): Boolean {
        val base = offer.base.budget
        val gain = offer.netTokens
        val tokens = (base.inputTokens - gain).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val forecast = base.copy(inputTokens = tokens, costs = null, prefix = offer.projectedPrefix)
        val after = carry(forecast, STAGE_READ_RISK)
        val rewrite = local.reusable?.let { old -> after.reusable?.let { (old - it).coerceAtLeast(0) } }
        val fee = if (offer.summaryInput != null && offer.summaryOutput != null) {
            rates?.summary(offer.summaryInput, offer.summaryOutput)
        } else offer.cost.toDouble()
        val accept = if (local.cost != null && after.cost != null && fee != null) {
            advances(local, after, gain, fee, early)
        } else {
            // No verified quote: don't buy a speculative future win. Test a short carry
            // against the independent request plus uncertainty, not a fictitious price.
            val loss = extraRebuild(base, forecast.copy(inputTokens = (base.localTokens - gain).coerceAtLeast(0).toInt()))
                ?: if (baseline.trend.warm) (baseline.trend.cacheRead - gain).coerceAtLeast(0) else 0L
            val margin = offer.uncertainty
            !early && gain >= MIN_GAIN && gain * minOf(3, horizon) > offer.cost + margin + loss
        }
        observer?.evaluated(Comparison.HANDOFF, accept, after)
        observer?.compared(Comparison.HANDOFF, accept, gain, fee?.toLong() ?: offer.cost, rewrite, horizon)
        return accept
    }

    /** Prefer lower-value groups, then the oldest. Stop at the first measured recovery;
     * don't borrow active material on the strength of an estimate for ordinary records. */
    private suspend fun recover(original: LocalOption, offers: MaintenanceCandidates): LocalOption {
        var local = original
        val groups = offers.trims().filter { it.soft && (it.savedTokens > 0 ||
            local.budget.bodyBytes > local.budget.bodyLimit && it.savedBytes > 0) }.sortedBy { it.priority }
        var start = 0
        while (start < groups.size && input.emergency(local.budget)) {
            val before = local.budget
            var need = if (input.rejected) 1L else before.inputTokens.toLong() - before.chatSendLimit
            var bytes = (before.bodyBytes - before.bodyLimit).coerceAtLeast(0)
            var end = start
            do {
                need -= groups[end].savedTokens
                bytes -= groups[end++].savedBytes
            } while (end < groups.size && groups[end].priority == groups[start].priority && (need > 0 || bytes > 0))
            val smaller = offers.trim(local, groups.subList(start, end))
            if (smaller != null && smaller.budget.improves(before)) local = smaller
            start = end
        }
        return local
    }

    suspend fun withHandoff(limits: SelectionTargets, offers: MaintenanceCandidates, choice: Selection): Selection {
        require(choice.handoff == null && limits.input === input && input.automatic)
        var local = choice.local
        var relaxed = choice.relaxed
        val allowed = input.mode == SelectionMode.AUTOMATIC && input.allowHandoff && !input.rejected
        val pending = limits.pressure(local.budget)
        val emergency = input.emergency(local.budget)
        val early = pending == null && !input.closedPhase
        val unverified = !emergency && (local.budget.reportedBase == null || local.budget.restored &&
            limits.pressure(local.budget.copy(inputTokens = local.budget.localTokens)) != pending)
        if (!emergency && choice.deferred != null) return choice
        if (unverified && !early) return choice.copy(deferred = "unverified_input")
        if (!emergency && (!allowed || unverified || early && (rates == null || preferred == null))) return choice
        val path = carry(local.budget)
        var target = limits.target
        if (early) {
            if (path.cost == null || shortfall(path) == 0 || growth <= 0) return choice
            target = (input.high - (horizon - 1L) * growth).coerceAtLeast(0).toInt()
            if (local.budget.inputTokens <= target) return choice
        }
        // Measure the legal escape even with a paid grant. Never exhaust the soft window
        // on top of an independent ordinary cut which can recover without borrowing.
        val fallback = if (emergency) recover(local, offers) else local
        if (!allowed || emergency && !input.emergency(fallback.budget)) {
            return choice.copy(local = fallback, relaxed = relaxed || fallback !== local)
        }
        var paid = offers.handoff(local, target, false, pending == null && input.closedPhase)
        if (emergency && paid?.relievesLimits != true) {
            local = fallback
            paid = offers.handoff(local, limits.emergencyTarget, true, false)?.takeIf { it.relievesLimits }
            if (paid != null || local !== choice.local) relaxed = true
        }
        val selected = choice.copy(local = local, relaxed = relaxed)
        paid ?: return selected
        require(paid.base === local)
        if (paid.source != null && paid.source == input.lastUnproductive) return selected.copy(skipped = "same_source")
        if (!emergency && !worthwhile(paid, path, early, offers.observer)) return selected.copy(deferred = "not_worthwhile")
        return selected.copy(handoff = paid, relaxed = relaxed, attempted = paid.source, reason = if (early) "growth" else choice.reason)
    }

    private companion object {
        const val MIN_GAIN = 256L
        const val STAGE_READ_RISK = 0.10
    }
}
