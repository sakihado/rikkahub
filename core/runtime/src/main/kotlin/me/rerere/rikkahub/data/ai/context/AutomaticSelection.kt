package me.rerere.rikkahub.data.ai.context

/** A projection over the same next steps, never a charge or an authorization. */
class PathEstimate internal constructor(
    val input: Int,
    val growth: Int,
    val horizon: Int,
    val hits: Int?,
    val rewrite: Int?,
    val tier: TierExposure?,
    val cost: Double?,
    val extraReads: Double,
    val reusable: Int?,
    val waitingLimit: Int?,
    val premium: Double,
)

/** Compare only offers bound to this preparation. No model calls, history access or future samples. */
internal class AutomaticSelection(private val limits: SelectionTargets, private val offers: MaintenanceCandidates) {
    private val input = limits.input
    private val baseline = offers.original.budget
    private val outlook = input.outlook
    private val rates = outlook?.rates
    private val initial = outlook?.compare(baseline, baseline)
    private val feedback = initial?.feedback
    private val samples = outlook?.prior.orEmpty()
    private val increments = (samples.takeLast(7).mapNotNull { it.change.growth } + listOfNotNull(initial?.growth)).sorted()
    // Median business growth sizes a batch; the decaying peak and positive error still limit runway.
    private val growth = increments.getOrNull(increments.size / 2) ?: baseline.trend.growth
    private val horizon = if (input.running.size > 1 || increments.count { it > 0 } >= 3) 8 else 2
    private val preferred = input.trigger.takeIf { it > 0 }
    private val deficit = feedback?.let {
        it.shortfall?.let { gap -> gap > 0 } ?: (it.steps >= 4 && it.estimatedHits * 100 < it.preference.percent * it.steps)
    } == true
    private val consecutive = feedback?.consecutive ?: 0
    private val waitingLimit = preferred?.let { size ->
        val extra = if (input.expansionPercent > 0) size.toLong() * input.expansionPercent / 100
        else minOf(size / 10L, maxOf(256L, growth * 2L))
        (size + extra).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    private val urgent = deficit || consecutive >= 2 || waitingLimit != null && baseline.inputTokens >= waitingLimit
    private val emergency = input.emergency(baseline)
    private val pressure = limits.pressure(baseline)
    private val tier = rates?.tier?.takeIf { it.multiplier > 1 && it.mode == TierMode.WHOLE }
    private val tierRisk = tier != null && (initial?.baseline?.tier == TierExposure.ABOVE ||
        initial?.baseline?.tier == TierExposure.BELOW && baseline.inputTokens.toLong() + growth > tier.above)
    private val anticipate = preferred != null && (deficit || input.targetPercent >= 90) && growth > 0 &&
        baseline.inputTokens.toLong() + growth > preferred
    private val needsRoom = pressure != null || tierRisk || anticipate
    private val desiredHits = if (deficit) horizon else (horizon * input.targetPercent + 99) / 100
    // Don't repeatedly spend a full premium after each rewrite. Debit observed *additional*
    // prefix loss, not the whole previous prefix or the cost of natural invalidation.
    private val premium = run {
        val recent = samples.takeLast(horizon)
        val carried = recent.sumOf { it.estimated.toLong() }
        val rebuilt = recent.sumOf { it.change.additionalRewrite?.toLong() ?: 0L }
        if (carried == 0L) 0.10 else (0.10 - rebuilt.toDouble() / carried).coerceAtLeast(0.0)
    }
    private class Path(val option: LocalOption, val kind: Comparison, val estimate: PathEstimate)
    private val paths = mutableListOf<Path>()

    private fun measure(option: LocalOption, kind: Comparison) {
        val budget = option.budget
        val change = if (option === offers.original) initial else outlook?.compare(baseline, budget)
        val forecast = change?.selected
        val reuse = forecast?.reuse?.estimate
        val rewrite = change?.additionalRewrite ?: baseline.trend.cacheRead.takeIf { baseline.trend.warm }
        var hits = 0
        var previous = 0
        var total: Double? = if (rates != null) 0.0 else null
        for (step in 0 until horizon) {
            val size = (budget.inputTokens + step.toLong() * growth).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (preferred != null && size <= preferred) hits++
            // Unknown reuse is not a free hit. Price a no-hit path; only project continued
            // reuse when a comparable step actually reported it. Rebuild is included once.
            val read = if (step == 0) reuse ?: 0 else if (reuse != null && initial?.baseline?.reuse?.estimate != null &&
                initial.baseline.reuse.estimate > 0) previous else 0
            total = total?.let { sum -> rates?.projected(size, read)?.let { sum + it } }
            previous = size
        }
        // One additional lookup can cost a whole main step. This is a risk weight, not
        // another invoice. Never give the same credit to reading an excerpt and restoring it.
        val reads = when (kind) {
            Comparison.RESTORE -> -1.0
            Comparison.REUSE -> 0.10
            else -> option.changes.sumOf { change ->
                if (change.from.signals.any { it == UseSignal.DUPLICATE || it == UseSignal.SUPERSEDED ||
                        it == UseSignal.PROCESSED || it == UseSignal.CLOSED_PHASE || it == UseSignal.HISTORY_COPY }) 0.0 else 0.02
            }.coerceAtMost(1.0)
        }
        val path = PathEstimate(budget.inputTokens, growth, horizon, hits.takeIf { preferred != null },
            rewrite, forecast?.tier, total?.let { it * (1 + reads / horizon) }, reads, reuse, waitingLimit, premium)
        paths += Path(option, kind, path)
    }

    private suspend fun propose() {
        measure(offers.original, Comparison.UNCHANGED)
        if (!needsRoom && !input.hasRedundancy && !input.canRestore) return
        val groups = (if (needsRoom || input.hasRedundancy) offers.trims() else emptyList()).filter { !it.soft && (it.savedTokens > 0 || baseline.bodyBytes > baseline.bodyLimit) }
        // Stable sort retains later locations first within an information class. Never
        // combine changes from mutually exclusive projections or count a saving twice.
        val eligible = groups.asReversed().filter { needsRoom || it.redundant }.sortedBy { it.priority }
        val release = eligible.sumOf { it.savedTokens }
        if (eligible.isNotEmpty() && (needsRoom || release >= 1024)) {
            val line = minOf(input.high, if (tierRisk) checkNotNull(tier).above else Int.MAX_VALUE)
            val missing = maxOf(1L, baseline.inputTokens.toLong() - line)
            val batch = maxOf(missing, baseline.inputTokens.toLong() - limits.target,
                missing + growth.toLong() * (desiredHits - 1))
            fun take(need: Long, merge: Boolean): List<TrimGroup> {
                var tokens = need
                var bytes = baseline.bodyBytes - baseline.bodyLimit
                return eligible.takeWhile { group ->
                    val include = tokens > 0 || bytes > 0 || merge && group.redundant
                    tokens -= group.savedTokens
                    bytes -= group.savedBytes
                    include
                }
            }
            val combined = take(batch, merge = true)
            val small = if (needsRoom) take(missing, merge = false) else combined
            for (set in listOf(small, combined).distinct()) {
                val trial = offers.trim(offers.original, set) ?: continue
                if (!trial.budget.improves(baseline)) continue
                if (needsRoom || baseline.localTokens - trial.budget.localTokens >= 1024) measure(trial, Comparison.TRIM)
            }
            // An underestimate or byte ceiling can leave the measured option short.
            if (emergency && combined.size < eligible.size && paths.all { input.emergency(it.option.budget) }) {
                offers.trim(offers.original, eligible)?.takeIf { it.budget.improves(baseline) }?.let { measure(it, Comparison.TRIM) }
            }
        }
        if (needsRoom && input.canReuse) {
            for (base in listOf(offers.original, paths.last().option).distinct()) {
                val reuse = offers.reuse(base, false) ?: continue
                if (reuse.budget.improves(base.budget)) measure(reuse, Comparison.REUSE)
            }
        }
        if (input.canRestore && !input.rejected && input.canMeasure && baseline.fits) {
            // May restore directly or exchange inactive history for an active dependency.
            for (base in listOf(offers.original, paths.last().option).distinct()) {
                val room = minOf(limits.remaining(base.budget), input.high - base.budget.inputTokens)
                if (room <= 0) continue
                val restored = offers.restore(base, room) ?: continue
                val after = restored.budget
                if (after.fits && limits.remaining(after) >= 0 && after.inputTokens <= input.high &&
                    (tier == null || baseline.inputTokens > tier.above || after.inputTokens.toLong() + growth <= tier.above)) {
                    measure(restored, Comparison.RESTORE)
                }
            }
        }
    }

    private fun select(): Path {
        val unchanged = paths.first()
        val legal = paths.filterNot { input.emergency(it.option.budget) }
        if (legal.isEmpty()) return paths.minBy { if (baseline.bodyBytes > baseline.bodyLimit) it.option.budget.bodyBytes else it.estimate.input.toLong() }
        val cheapest = legal.mapNotNull { it.estimate.cost }.minOrNull()
        val reasonable = legal.filter { path ->
            val e = path.estimate
            if (cheapest != null && e.cost != null) return@filter e.cost <= cheapest * (1 + premium)
            if (path === unchanged || emergency || path.kind == Comparison.RESTORE) return@filter true
            // Tariff unknown: don't extrapolate currency or equate a whole warm prompt to
            // the lost prefix. A short wait can batch a small, expensive early rewrite.
            val gain = baseline.localTokens.toLong() - path.option.budget.localTokens
            val rewrite = e.rewrite ?: 0
            val warm = baseline.trend.warm || (initial?.baseline?.reuse?.estimate ?: 0) > 0
            return@filter !warm || urgent || rewrite < gain * horizon || !baseline.fits
        }
        fun rank(path: Path): Int {
            val e = path.estimate
            val high = input.high
            return when {
                !path.option.budget.fits -> Int.MAX_VALUE
                path.kind == Comparison.RESTORE -> -2
                tierRisk && e.tier != TierExposure.BELOW -> horizon + 2
                !needsRoom && path.kind == Comparison.TRIM -> -1
                e.input > high || pressure == "preference" && e.input == high -> horizon + 1
                pressure == "headroom" && limits.remaining(path.option.budget) < 0 -> horizon + 1
                pressure == "preference" && growth == 0 && e.input > limits.target -> 1
                e.hits != null -> (desiredHits - e.hits).coerceAtLeast(0)
                else -> 0
            }
        }
        return reasonable.minWithOrNull(compareBy<Path> { rank(it) }
            .thenBy { if (it.estimate.input > input.high) it.estimate.input else 0 }
            .thenBy { it.estimate.rewrite ?: 0 }
            .thenBy { it.estimate.extraReads }
            .thenByDescending { it.estimate.input }) ?: unchanged
    }

    suspend fun choose(): Selection {
        propose()
        val best = select()
        offers.observer?.let { observer -> paths.forEach { observer.evaluated(it.kind, it === best, it.estimate) } }
        var local = best.option
        var relaxed = false
        val reason = when {
            best.kind == Comparison.RESTORE -> "active_evidence"
            emergency -> pressure
            tierRisk -> "price_tier"
            pressure != null -> pressure
            anticipate -> "growth"
            best.kind == Comparison.TRIM -> "redundancy"
            input.closedPhase -> "closed_phase"
            else -> null
        }
        if (input.emergency(local.budget) && input.canReuse) {
            offers.reuse(local, true)?.takeIf { it.budget.improves(local.budget) }?.let { local = it; relaxed = true }
        }
        val wait = local === offers.original && paths.size > 1 && !emergency
        val pending = limits.pressure(local.budget)
        // New summaries retain their independent authorization, verification and benefit
        // gates until the paid-path comparison. A speculative price or trend is not a grant.
        val paidAllowed = input.mode == SelectionMode.AUTOMATIC && input.allowHandoff && !input.rejected
        fun unverified() = !input.emergency(local.budget) && (local.budget.reportedBase == null ||
            local.budget.restored && limits.pressure(local.budget.copy(inputTokens = local.budget.localTokens)) != limits.pressure(local.budget))
        suspend fun proposeHandoff(borrow: Boolean): HandoffOption? {
            if (!paidAllowed || unverified() || wait) return null
            val closed = limits.pressure(local.budget) == null
            if (closed && !input.closedPhase) return null
            return offers.handoff(local, if (borrow) limits.emergencyTarget else limits.target, borrow, closed)
        }
        var paid = proposeHandoff(false)
        if (input.emergency(local.budget) && paid?.relievesLimits != true) {
            val soft = offers.trims().filter { it.soft && (it.savedTokens > 0 || local.budget.bodyBytes > local.budget.bodyLimit) }
                .sortedBy { it.priority }
            var start = 0
            while (start < soft.size && input.emergency(local.budget)) {
                val before = local.budget
                var need = if (input.rejected) 1L else before.inputTokens.toLong() - before.chatSendLimit
                var bytes = before.bodyBytes - before.bodyLimit
                var end = start
                do {
                    need -= soft[end].savedTokens
                    bytes -= soft[end++].savedBytes
                } while (end < soft.size && (need > 0 || bytes > 0))
                val smaller = offers.trim(local, soft.subList(start, end)) ?: break
                if (!smaller.budget.improves(before)) break
                local = smaller
                relaxed = true
                start = end
            }
            paid = if (input.emergency(local.budget)) proposeHandoff(true)?.takeIf { it.relievesLimits } else null
            if (paid != null) relaxed = true
        }
        var deferred = when {
            wait -> if (rates != null) "rewrite_cost" else "wait_batch"
            (pending != null || input.closedPhase) && unverified() -> "unverified_input"
            else -> null
        }
        if (paid != null && !input.emergency(local.budget)) {
            val rewrite = initial?.selected?.reuse?.estimate ?: if (baseline.trend.warm) baseline.trend.cacheRead else 0
            val steps = if (input.running.size > 1) 3 else 2
            val accept = paid.netTokens > 0 && paid.netTokens * steps > paid.cost + rewrite
            offers.observer?.compared(Comparison.HANDOFF, accept, paid.netTokens, paid.cost, rewrite, steps)
            if (!accept) { paid = null; deferred = "not_worthwhile" }
        }
        val attempted = paid?.source
        val skipped = if (attempted != null && attempted == input.lastUnproductive && !input.emergency(local.budget)) {
            paid = null
            "same_source"
        } else null
        val blocked = preferred != null && local.budget.inputTokens > preferred && !wait && paid == null && paths.size == 1
        return Selection(local, paid, if (blocked) "protected_floor" else reason, deferred, skipped, attempted, relaxed)
    }
}
