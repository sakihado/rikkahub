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
    private val tier = rates?.tier?.takeIf { tier ->
        tier.multiplier > 1 && tier.mode == TierMode.WHOLE && tier.items.any { it != ChargeItem.OUTPUT }
    }
    // Risk opens a comparison, not a new ceiling. Price the point estimates as before:
    // neither a possible crossing nor a burst proves the whole request will be surcharged.
    private val upper = initial?.baseline?.size?.last ?: baseline.inputTokens
    private val tierRisk = tier != null && upper.toLong() + growth > tier.above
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
    private class Path(val option: LocalOption, val kind: Comparison, val estimate: PathEstimate, val upper: Int)
    private val paths = mutableListOf<Path>()
    private val subsequentReuse = when {
        (initial?.baseline?.reuse?.estimate ?: 0) > 0 -> Int.MAX_VALUE
        initial?.baseline?.reuse?.expired == true || initial?.baseline?.reuse?.possible == null -> 0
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
        val rewrite = change?.additionalRewrite ?: baseline.trend.cacheRead.takeIf { baseline.trend.warm }
        var hits = 0
        var previous = 0
        var total: Double? = if (rates != null) 0.0 else null
        for (step in 0 until horizon) {
            val size = (budget.inputTokens + step.toLong() * growth).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (preferred != null && size <= preferred) hits++
            // The first request pays for its own rewrite. A miss on one attempt does not
            // imply all subsequent append-only requests must rebuild that same prefix.
            val read = when {
                reuse == null -> 0
                step == 0 -> reuse
                else -> minOf(previous, subsequentReuse)
            }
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
        paths += Path(option, kind, path, forecast?.size?.last ?: budget.inputTokens)
    }

    /** Host groups are indivisible and in history order. Compare a short suffix AND
     * information-first choices; an early redundant group cannot veto a cheap late cut. */
    private fun cuts(
        tail: List<TrimGroup>, missing: Long, batch: Long, bytes: Long,
    ): List<List<TrimGroup>> {
        val byValue = tail.sortedBy { it.priority }
        fun take(order: List<TrimGroup>, need: Long, merge: Boolean = false): List<TrimGroup> {
            var tokens = need
            var body = bytes.coerceAtLeast(0)
            return order.takeWhile { group ->
                val include = tokens > 0 || body > 0 || merge && group.redundant
                tokens -= group.savedTokens
                body -= group.savedBytes
                include
            }
        }
        return listOf(take(tail, missing), take(byValue, missing), take(tail, batch), take(byValue, batch, merge = true))
            .filter { it.isNotEmpty() }.distinctBy { it.toSet() }
    }

    private fun room(now: RequestBudget): Int {
        val headroom = minOf(limits.remaining(now), input.high - now.inputTokens)
        if (tier == null || baseline.inputTokens > tier.above) return headroom
        val belowTier = tier.above.toLong() - now.inputTokens - growth
        return minOf(headroom.toLong(), belowTier).coerceAtLeast(Int.MIN_VALUE.toLong()).toInt()
    }

    private suspend fun propose() {
        val original = offers.original
        measure(original, Comparison.UNCHANGED)

        // Probe real demand first. A partial read, manually folded item or inactive
        // reference never opens an exchange. An oversized trial is not a send candidate.
        val direct = if (input.canRestore && input.canMeasure && !input.rejected && baseline.fits) {
            offers.restore(original, room(baseline).coerceAtLeast(0))
        } else null
        fun fits(restored: LocalOption) = restored.budget.fits && room(restored.budget) >= 0
        val exchange = direct?.takeUnless(::fits)?.budget
        if (direct != null && exchange == null) measure(direct, Comparison.RESTORE)
        if (!needsRoom && !input.hasRedundancy && exchange == null) return

        val bytePressure = baseline.bodyBytes > baseline.bodyLimit || exchange != null && exchange.bodyBytes > exchange.bodyLimit
        val tail = offers.trims().asReversed().filter { !it.soft && (it.savedTokens > 0 || bytePressure && it.savedBytes > 0) }
        val trials = mutableMapOf<Set<TrimGroup>, LocalOption?>()
        suspend fun trial(groups: List<TrimGroup>): LocalOption? {
            val key = groups.toSet()
            if (key !in trials) trials[key] = offers.trim(original, groups)?.takeIf { it.budget.improves(baseline) }
            return trials[key]
        }
        val eligible = if (needsRoom) tail else tail.filter { it.redundant }
        val release = eligible.sumOf { it.savedTokens }
        if (eligible.isNotEmpty() && (needsRoom || release >= 1024)) {
            val gap = if (tierRisk) upper.toLong() - checkNotNull(tier).above else 0L
            val missing = maxOf(1L, baseline.inputTokens.toLong() - input.high, gap)
            val batch = maxOf(missing, baseline.inputTokens.toLong() - limits.target,
                missing + growth.toLong() * (desiredHits - 1))
            val candidates = if (needsRoom) {
                cuts(eligible, missing, batch, baseline.bodyBytes - baseline.bodyLimit)
            } else listOf(eligible)
            for (set in candidates) {
                val option = trial(set) ?: continue
                if (needsRoom || baseline.localTokens - option.budget.localTokens >= 1024) measure(option, Comparison.TRIM)
            }
            if (emergency && paths.all { input.emergency(it.option.budget) } && tail.toSet() !in trials) {
                trial(tail)?.let { measure(it, Comparison.TRIM) }
            }
        }
        // Keep independent candidates separate from bases tested solely for an exchange.
        val reduced = paths.filter { it.kind == Comparison.TRIM }.minByOrNull { it.estimate.input }?.option
        val bases = mutableSetOf<LocalOption>()
        if (exchange != null) {
            // Estimate only the shortfall. Never publish a speculative eviction on its
            // own. Rebind the reversal and check the *combined* compiled request below.
            val need = maxOf(0L, -room(exchange).toLong())
            for (set in cuts(tail, need, need, exchange.bodyBytes - exchange.bodyLimit)) {
                trial(set)?.let(bases::add)
            }
        }
        if ((needsRoom || exchange != null) && input.canReuse) {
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
                tierRisk && e.tier != TierExposure.BELOW -> horizon + 3
                tierRisk && path.upper.toLong() + growth > checkNotNull(tier).above -> horizon + 2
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
