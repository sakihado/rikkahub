package me.rerere.rikkahub.data.ai.context

/** A projection over the same next steps, never a charge or an authorization. */
class PathEstimate(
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
    private val waitingLimit = preferred?.let { size ->
        val extra = if (input.expansionPercent > 0) size.toLong() * input.expansionPercent / 100
        else minOf(size / 10L, maxOf(256L, growth * 2L))
        (size + extra).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    private val emergency = input.emergency(baseline)
    private val pressure = limits.pressure(baseline)
    private val tier = rates?.tier?.takeIf { tier ->
        tier.multiplier > 1 && tier.mode == TierMode.WHOLE && tier.items.any { it != ChargeItem.OUTPUT }
    }
    // Risk opens a comparison, not a new ceiling. Price the point estimates as before:
    // neither a possible crossing nor a burst proves the whole request will be surcharged.
    private val upper = initial?.baseline?.size?.last ?: baseline.inputTokens
    private val tierRisk = tier != null && upper.toLong() + growth > tier.above
    private val needsRoom = pressure != null || tierRisk
    private val common = initial?.baseline?.reuse?.common
    // Don't repeatedly spend a full premium after each rewrite. Debit observed *additional*
    // prefix loss, not the whole previous prefix or the cost of natural invalidation.
    private val premium = run {
        val recent = samples.takeLast(horizon)
        val carried = recent.sumOf { it.estimated.toLong() }
        val rebuilt = recent.sumOf { it.change.additionalRewrite?.toLong() ?: 0L }
        if (carried == 0L) 0.10 else (0.10 - rebuilt.toDouble() / carried).coerceAtLeast(0.0)
    }
    private class Path(val option: LocalOption, val kind: Comparison, val estimate: PathEstimate, val upper: Int)
    private val paths = mutableListOf<Path>()
    private val subsequentReuse = when {
        (initial?.baseline?.reuse?.estimate ?: 0) > 0 -> Int.MAX_VALUE
        initial?.baseline?.reuse?.possible == null -> 0
        // A confirmed creation or the hit immediately before a miss is evidence only
        // for subsequent appends. Missing reports and cold starts without either are not.
        samples.lastOrNull()?.cacheRead == 0 -> samples.last().cacheWrite?.takeIf { it > 0 }
            ?: samples.getOrNull(samples.lastIndex - 1)?.cacheRead ?: 0
        else -> 0
    }

    private fun measure(option: LocalOption, kind: Comparison) {
        val budget = option.budget
        val change = if (option === offers.original) initial else outlook?.compare(baseline, budget)
        val forecast = change?.selected
        val reuse = forecast?.reuse?.estimate
        val rewrite = change?.additionalRewrite
        var hits = 0
        var previous = 0
        var total: Double? = if (rates != null && reuse != null) 0.0 else null
        for (step in 0 until horizon) {
            val size = (budget.inputTokens + step.toLong() * growth).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (preferred != null && size <= preferred) hits++
            // The first request pays for its own rewrite. A miss on one attempt does not
            // imply all subsequent append-only requests must rebuild that same prefix.
            total = total?.let { sum ->
                val read = if (step == 0) checkNotNull(reuse) else minOf(previous, subsequentReuse)
                rates?.projected(size, read)?.let { sum + it }
            }
            previous = size
        }
        // One additional lookup can cost a whole main step. This is a risk weight, not
        // another invoice. Never give the same credit to reading an excerpt and restoring it.
        val reads = when (kind) {
            Comparison.RESTORE -> -1.0
            Comparison.REUSE -> 0.10
            else -> readRisk(option)
        }
        val path = PathEstimate(budget.inputTokens, growth, horizon, hits.takeIf { preferred != null },
            rewrite, forecast?.tier, total?.let { it * (1 + reads / horizon) }, reads, reuse, waitingLimit, premium)
        paths += Path(option, kind, path, forecast?.size?.last ?: budget.inputTokens)
    }

    // A processed result is still a possible lookup. In particular, a small saving
    // on a large request need not justify even a low risk of one extra main step.
    private fun readRisk(option: LocalOption) =
        (option.changes.count { UseSignal.DUPLICATE !in it.from.signals } * 0.02).coerceAtMost(1.0)

    private fun mature(group: TrimGroup) = group.redundant && group.changes.all { (fact, _) ->
        fact.batch != null && fact.recoverable && fact.protections.isEmpty() && fact.previous == null &&
            fact.carriesResult && fact.signals.any {
                it == UseSignal.PROCESSED || it == UseSignal.DUPLICATE || it == UseSignal.SUPERSEDED
            } && fact.signals.none {
                it == UseSignal.RECALLED || it == UseSignal.RECENT_ACCESS || it == UseSignal.EXPLICIT ||
                    it == UseSignal.COMPARISON || it == UseSignal.FULL_READ || it == UseSignal.ATTACHMENT
            }
    }

    private fun room(now: RequestBudget): Int {
        val headroom = minOf(limits.remaining(now), input.high - now.inputTokens)
        if (tier == null || baseline.inputTokens > tier.above) return headroom
        val belowTier = tier.above.toLong() - now.inputTokens - growth
        return minOf(headroom.toLong(), belowTier).coerceAtLeast(Int.MIN_VALUE.toLong()).toInt()
    }

    // A suffix is a bounded alternative for an expensive rewrite or an active exchange,
    // not a standing instruction to stop as soon as the preference is reached.
    private fun suffix(groups: List<TrimGroup>, tokens: Long, bytes: Long): List<TrimGroup> {
        var need = tokens
        var body = bytes.coerceAtLeast(0)
        return groups.asReversed().takeWhile { group ->
            (need > 0 || body > 0).also {
                need -= group.savedTokens
                body -= group.savedBytes
            }
        }
    }

    private fun costlyRewrite(path: Path): Boolean {
        val gain = baseline.localTokens.toLong() - path.option.budget.localTokens
        val loss = path.estimate.rewrite ?: return false
        return (initial?.baseline?.reuse?.estimate ?: 0) > 0 && loss - gain > gain
    }

    private suspend fun propose() {
        val original = offers.original
        measure(original, Comparison.UNCHANGED)
        fun fits(option: LocalOption) = option.budget.fits && room(option.budget) >= 0
        val direct = if (input.canRestore && input.canMeasure && !input.rejected && baseline.fits) {
            offers.restore(original, room(baseline).coerceAtLeast(0))
        } else null
        if (direct != null && fits(direct)) {
            measure(direct, Comparison.RESTORE)
            return
        }
        val exchange = direct?.budget
        val spare = !needsRoom && exchange == null
        if (spare && (common == null || common >= (outlook?.previousEnd ?: 0) || !input.hasRedundancy)) return

        val bytePressure = baseline.bodyBytes > baseline.bodyLimit || exchange != null && exchange.bodyBytes > exchange.bodyLimit
        val all = offers.trims().filter { !it.soft && (it.savedTokens > 0 || bytePressure && it.savedBytes > 0) }
        val trials = mutableMapOf<Set<TrimGroup>, LocalOption?>()
        suspend fun trial(groups: List<TrimGroup>): LocalOption? {
            if (groups.isEmpty()) return null
            val key = groups.toSet()
            if (key !in trials) trials[key] = offers.trim(original, groups)?.takeIf { it.budget.improves(baseline) }
            return trials[key]
        }
        if (spare) {
            val merged = trial(all.filter(::mature)) ?: return
            val before = common ?: return
            val after = outlook?.compare(baseline, merged.budget)?.selected?.reuse?.common ?: return
            val gain = baseline.localTokens - merged.budget.localTokens
            if (after >= before && fits(merged) && gain >= 1024 && gain > baseline.localTokens * readRisk(merged)) {
                measure(merged, Comparison.TRIM)
            }
            return
        }

        if (needsRoom && all.isNotEmpty()) {
            // Keep at most the newest ordinary, still resident group. Do not trade
            // repeated rewrites for it: allow for the next normal append, not a quota.
            val edge = all.lastOrNull { group ->
                group.priority == MaterialUse.ORDINARY && !group.redundant && group.changes.any { it.from.carriesResult }
            }
            val rest = if (edge == null) all else all - edge
            val gap = maxOf(1L, -limits.remaining(baseline).toLong(), baseline.inputTokens.toLong() - input.high,
                if (tierRisk) upper.toLong() + growth - checkNotNull(tier).above else 0L)
            val needed = maxOf(gap, baseline.inputTokens.toLong() + growth - input.high)
            val bytes = baseline.bodyBytes - baseline.bodyLimit
            val keep = edge != null && !emergency && rest.sumOf { it.savedTokens } >= needed
            // A rejection gives no exact shortfall. First try a complete late group,
            // not an indiscriminate purge of everything eligible on the rejected view.
            val reduced = when {
                input.rejected -> trial(suffix(all, gap, bytes))
                keep -> trial(rest)
                else -> null
            }
            if (reduced != null) measure(reduced, Comparison.TRIM)
            if (reduced == null || input.emergency(reduced.budget) || !input.rejected &&
                (!fits(reduced) || reduced.budget.inputTokens.toLong() + growth > input.high ||
                    tierRisk && paths.last().upper.toLong() + growth > checkNotNull(tier).above)) {
                trial(all)?.let { measure(it, Comparison.TRIM) }
            }
            // Removing 244K from a 260K lost prefix leaves only 16K of extra work.
            // Only reopen the position trade-off if that residual actually matters.
            val cut = paths.last()
            if (!input.rejected && all.size > 1 && (cut.option === original || costlyRewrite(cut))) {
                val tail = suffix(all, gap, bytes)
                if (tail.toSet() !in trials) trial(tail)?.let { measure(it, Comparison.TRIM) }
            }
        }
        val reduced = paths.filter { it.kind == Comparison.TRIM }.minByOrNull { it.estimate.input }?.option
        // Bases used only for an exchange are never independently selectable.
        val bases = mutableSetOf<LocalOption>()
        if (exchange != null) {
            val tail = suffix(all, -room(exchange).toLong(), exchange.bodyBytes - exchange.bodyLimit)
            trial(tail)?.let(bases::add)
            trial(all)?.let(bases::add)
        }
        if (input.canReuse) {
            val combined = reduced ?: bases.minByOrNull { it.budget.inputTokens }
            for (base in listOfNotNull(original, combined)) {
                val reuse = offers.reuse(base, false) ?: continue
                if (!reuse.budget.improves(base.budget)) continue
                if (needsRoom && (base === original || base === reduced)) measure(reuse, Comparison.REUSE)
                if (exchange != null) bases.add(reuse)
            }
        }
        for (base in bases) {
            val space = room(base.budget)
            if (space <= 0) continue
            val restored = offers.restore(base, space) ?: continue
            if (fits(restored)) measure(restored, Comparison.RESTORE)
        }
    }

    // Only an observed, continuing sequence of small releases can buy one step.
    // No stock prediction, future credit, or timer. A miss is not a warm prefix.
    private fun canBatch(path: Path): Boolean {
        if (pressure != "preference" || tierRisk || rates != null || waitingLimit == null ||
            baseline.inputTokens >= waitingLimit || deficit || feedback?.consecutive != 0 || path.kind != Comparison.TRIM ||
            !costlyRewrite(path) || path.option.changes.map { it.from.batch }.distinct().size != 1) return false
        if (feedback.steps >= 4 && feedback.measuredPercent != null &&
            feedback.hits * 100 < (feedback.measured + 1) * input.targetPercent) return false
        val last = samples.lastOrNull()?.change ?: return false
        return last.savedTokens > 0 && (last.additionalRewrite ?: 0) > 0 && (initial?.growth ?: 0) > 0
    }

    private fun select(): Path {
        val unchanged = paths.first()
        val legal = paths.filterNot { input.emergency(it.option.budget) }
        if (legal.isEmpty()) return paths.minBy {
            if (baseline.bodyBytes > baseline.bodyLimit) it.option.budget.bodyBytes else it.estimate.input.toLong()
        }
        legal.firstOrNull { it.kind == Comparison.RESTORE }?.let { return it }
        val cheapest = legal.mapNotNull { it.estimate.cost }.minOrNull()
        val reasonable = legal.filter { path ->
            val cost = path.estimate.cost
            when {
                emergency -> true
                !needsRoom -> cost == null || unchanged.estimate.cost?.let { cost < it } != false
                cost != null && cheapest != null -> cost <= cheapest * (1 + premium)
                else -> pressure != null || path === unchanged
            }
        }
        fun rank(path: Path): Int {
            val budget = path.option.budget
            return when {
                !budget.fits -> 4
                limits.remaining(budget) < 0 -> 3
                tierRisk && path.upper.toLong() + growth > checkNotNull(tier).above -> 2
                budget.inputTokens > input.high -> 1
                else -> 0
            }
        }
        // A late cut has to save real reconstruction, not just report less lost
        // prefix because it kept nearly as much extra material on the wire.
        val stock = reasonable.firstOrNull { it.kind == Comparison.TRIM }
        val candidates = reasonable.filter { path ->
            if (path.kind != Comparison.TRIM || stock == null || path === stock || rank(path) < rank(stock)) return@filter true
            val extra = path.option.budget.localTokens.toLong() - stock.option.budget.localTokens
            val saved = (stock.estimate.rewrite ?: 0).toLong() - (path.estimate.rewrite ?: 0)
            extra <= 0 || saved > extra * 2
        }
        return candidates.minWithOrNull(compareBy<Path> { rank(it) }
            .thenBy { if (rank(it) > 0) it.estimate.input else 0 }
            .thenBy { if (it === unchanged) 1 else 0 }
            .thenBy { if (it.kind == Comparison.REUSE) 1 else 0 }
            .thenBy { it.estimate.rewrite ?: Int.MAX_VALUE }
            .thenBy { it.estimate.extraReads }) ?: unchanged
    }

    suspend fun choose(): Selection {
        propose()
        val best = select()
        val batch = canBatch(best)
        val chosen = if (batch) paths.first() else best
        var local = chosen.option
        var relaxed = false
        val reason = when {
            chosen.kind == Comparison.RESTORE -> "active_evidence"
            emergency -> pressure
            tierRisk -> "price_tier"
            pressure != null -> pressure
            chosen.kind == Comparison.TRIM -> "redundancy"
            input.closedPhase -> "closed_phase"
            else -> null
        }
        if (input.emergency(local.budget) && input.canReuse) {
            offers.reuse(local, true)?.takeIf { it.budget.improves(local.budget) }?.let { local = it; relaxed = true }
        }
        val wait = local === offers.original && paths.size > 1 && !emergency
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
                var bytes = (before.bodyBytes - before.bodyLimit).coerceAtLeast(0)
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
        val selected = paths.firstOrNull { it.option === local } ?: run {
            measure(local, if (local.changes.any { it.to == Presentation.COVERED }) Comparison.REUSE else Comparison.TRIM)
            paths.last()
        }
        offers.observer?.let { observer -> paths.forEach { observer.evaluated(it.kind, it === selected, it.estimate) } }
        val pending = limits.pressure(local.budget)
        var deferred = when {
            wait -> if (batch) "wait_batch" else "rewrite_cost"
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
