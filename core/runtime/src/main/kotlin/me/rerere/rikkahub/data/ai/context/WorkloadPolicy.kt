package me.rerere.rikkahub.data.ai.context

/** Existing workload policy. Only this implementation needs growth and cache observations. */
object WorkloadPolicy : ResourcePolicy {
    private val ResourceSnapshot.horizon get() = if (running.size > 1) 2 else 1

    override fun considerPhase(net: Long, relieves: Boolean, chat: RequestBudget) =
        if (chat.fits) net > 0 else relieves

    override fun restore(options: List<Restoration>, room: Int): List<Restoration> {
        // One competing projection is cheap to measure, even if the estimate is pessimistic.
        if (options.size <= 1) return options
        var remaining = room.toLong()
        val ordered = options.sortedWith(compareByDescending<Restoration> { it.stage }
            .thenByDescending { it.position }.thenByDescending { it.index })
        return buildList {
            for (item in ordered) {
                if (item.tokens > remaining || !containsAll(item.requires)) continue
                add(item)
                remaining -= item.tokens
            }
        }
    }

    override fun targets(input: ResourceSnapshot): SelectionTargets {
        val budget = input.baseline
        val growth = maxOf(256L, budget.trend.growth.toLong(), input.running.maxOrNull() ?: 0L)
        val runway = minOf(budget.inputLimit / 3L, growth * input.horizon + budget.trend.error)
        return SelectionTargets(input, runway.toInt())
    }

    override fun acceptGenerated(mode: SelectionMode, base: RequestBudget, result: RequestBudget) = when (mode) {
        SelectionMode.AGENT -> result.fits
        SelectionMode.AUTOMATIC -> result.fits && result.improves(base)
        SelectionMode.HANDOFF -> true
        SelectionMode.MANUAL -> result.localTokens < base.localTokens
        SelectionMode.TRIM, SelectionMode.RECOVERY -> false
    }

    override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
        val input = limits.input
        val original = offers.original
        val initial = original.budget
        val goal = input.requested != null
        val smart = input.smart
        val recovery = input.mode == SelectionMode.RECOVERY
        fun unverified(now: RequestBudget): Boolean {
            if (!smart || goal || input.emergency(now)) return false
            if (now.reportedBase == null) return true
            return now.restored && limits.pressure(now.copy(inputTokens = now.localTokens)) != limits.pressure(now)
        }
        fun worthwhile(kind: Comparison, gain: Long, cost: Long = 0): Boolean {
            val rewrite = if (initial.trend.warm) initial.trend.cacheRead else 0
            val horizon = input.horizon
            val accept = gain * (horizon + 1) > cost + rewrite
            offers.observer?.compared(kind, accept, gain, cost, rewrite, horizon)
            return accept
        }
        fun useful(gain: Long): Boolean {
            if (gain >= 1024) return worthwhile(Comparison.REDUNDANCY, gain)
            offers.observer?.compared(Comparison.REDUNDANCY, false, gain, null, null, null)
            return false
        }
        val pressure = limits.pressure(initial)
        val unknown = unverified(initial)
        var deferred = if (unknown && (pressure != null || limits.pressure(initial.copy(inputTokens = initial.localTokens)) != null)) {
            "unverified_input"
        } else null
        var reason = pressure.takeUnless { unknown }
        var local = original
        var relaxed = false
        val groups = if (input.explicit || input.attachmentsOnly) emptyList() else offers.trims().sortedBy { it.priority }

        suspend fun trim(soft: Boolean) {
            val spare = smart && !goal && reason == null
            val all = !smart && !goal || spare
            val eligible = groups.filter {
                it.soft == soft && (!spare || it.redundant) && (!smart || it.savedTokens > 0 || local.budget.bodyBytes > local.budget.bodyLimit)
            }
            if (spare && !useful(eligible.sumOf { it.savedTokens })) return
            val remaining = eligible.iterator()
            val target = if (soft) limits.emergencyTarget else limits.target
            while (remaining.hasNext()) {
                val before = local.budget
                if (!all && before.inputTokens <= target && (goal || before.fits)) break
                val selected = mutableListOf<TrimGroup>()
                var tokens = before.inputTokens.toLong() - target
                var bytes = (before.bodyBytes - before.bodyLimit).coerceAtLeast(0)
                do {
                    val next = remaining.next()
                    tokens -= next.savedTokens
                    bytes -= next.savedBytes
                    selected += next
                } while (remaining.hasNext() && (all || tokens > 0 || bytes > 0))
                val discretionary = !goal && !input.emergency(before)
                if (smart && discretionary && !worthwhile(Comparison.TRIM_ESTIMATE, selected.sumOf { it.savedTokens })) break
                val tested = offers.trim(local, selected) ?: break
                if (smart && (input.canMeasure || !input.online)) {
                    val gain = before.localTokens.toLong() - tested.budget.localTokens
                    if (input.canMeasure && !tested.budget.improves(before) || discretionary && !worthwhile(Comparison.TRIM, gain) || spare && !useful(gain)) break
                }
                if (spare) reason = "redundancy"
                local = tested
                if (soft && local.budget.fits || unverified(local.budget)) break
            }
        }
        trim(false)
        if (input.attachmentsOnly || input.attachments && (input.explicit || !smart && !goal ||
                !unverified(local.budget) && limits.pressure(local.budget) != null)) {
            local = offers.omit(local, if (!goal || input.explicit) null else local.budget.inputTokens.toLong() - limits.target)
        }
        if (smart && input.canReuse && !unverified(local.budget) && limits.pressure(local.budget) != null) {
            for (borrow in listOf(false, true)) {
                val before = local.budget
                if (borrow && !input.emergency(before)) break
                val tested = offers.reuse(local, borrow) ?: break
                if (tested === local) continue
                val gain = before.localTokens.toLong() - tested.budget.localTokens
                if (!tested.budget.improves(before) || !goal && !input.emergency(before) && !worthwhile(Comparison.REUSE, gain)) break
                local = tested
                relaxed = borrow
            }
        }
        var paid: HandoffOption? = null
        var attempted: String? = null
        var skipped: String? = null
        val pending = limits.pressure(local.budget)
        when {
            input.explicit -> {
                val agent = input.mode == SelectionMode.AGENT
                reason = if (agent) "agent" else if (goal) "goal" else "manual"
                paid = try {
                    offers.handoff(local, limits.target.takeIf { goal }, borrow = false, closed = false)
                } catch (error: ContextStateException) {
                    if (!error.budgetExceeded || !agent && !input.preview) throw error
                    skipped = "handoff_budget"
                    null
                }
                if (agent) {
                    attempted = paid?.source
                    if (attempted == null) skipped = skipped ?: "no_safe_range"
                    else if (attempted == input.lastUnproductive) skipped = "same_source"
                    if (skipped != null) paid = null
                }
                if (paid == null) local = original // omission cannot replace an explicit handoff
            }
            recovery -> if (input.emergency(local.budget)) {
                relaxed = true
                trim(true)
            }
            unverified(local.budget) && (pending != null || input.closedPhase) -> deferred = "unverified_input"
            smart && (pending != null || !goal && input.closedPhase) -> {
                val closed = pending == null
                if (closed && reason == null) reason = "closed_phase"
                suspend fun propose(borrow: Boolean, phase: Boolean) = offers.handoff(local,
                    if (relaxed && input.emergency(local.budget)) limits.emergencyTarget else limits.target, borrow, phase)
                paid = propose(false, closed)
                if (input.emergency(local.budget) && paid?.relievesLimits != true) {
                    relaxed = true
                    trim(true)
                    paid = if (!unverified(local.budget) && limits.pressure(local.budget) != null) {
                        propose(input.emergency(local.budget), false)
                    } else null
                }
                if (input.automatic && !local.budget.fits && paid?.relievesLimits == false) paid = null
                if (paid != null && !input.emergency(local.budget) && (paid.netTokens <= 0 || !worthwhile(Comparison.HANDOFF, paid.netTokens, paid.cost))) {
                    deferred = "not_worthwhile"
                    paid = null
                }
                if (paid != null) {
                    if (closed) reason = "closed_phase"
                    attempted = paid.source
                    if (!input.emergency(local.budget) && attempted != null && attempted == input.lastUnproductive) {
                        skipped = "same_source"
                        paid = null
                    }
                }
            }
        }
        if (smart && !input.rejected && !relaxed && paid == null && input.canMeasure && initial.fits &&
            local.budget.fits && limits.remaining(local.budget) >= 0) {
            val restored = offers.restore(local, limits.remaining(local.budget))
            val fits = restored != null && restored.budget.fits && limits.remaining(restored.budget) >= 0
            if (restored != null) offers.observer?.compared(Comparison.RESTORE, fits,
                local.budget.localTokens.toLong() - restored.budget.localTokens, null, null, null)
            if (restored != null && fits) {
                local = restored
                reason = "active_evidence"
            }
        }
        if (!input.automatic && input.mode != SelectionMode.AGENT) {
            if (paid == null && local === original && skipped == null) {
                skipped = deferred ?: if ((smart || goal) && reason == null) "sufficient" else "no_safe_range"
            }
            if (!smart) reason = if (goal) "goal" else "manual"
        }
        return Selection(local, paid, reason, deferred, skipped, attempted, relaxed)
    }
}
