package me.rerere.rikkahub.data.ai.context

/** The online comparison and explicit/manual selection share the same legal offers and review. */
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
            // If none fits, measure one legal reversal to size a possible exchange. This
            // is only a trial; the automatic selector checks the final combined limits.
            if (isEmpty()) ordered.firstOrNull { it.requires.isEmpty() }?.let(::add)
        }
    }

    override fun targets(input: ResourceSnapshot): SelectionTargets {
        if (input.directed) return SelectionTargets(input)
        val budget = input.baseline
        val growth = maxOf(256L, budget.trend.growth.toLong(), input.running.maxOrNull() ?: 0L)
        val runway = minOf(budget.inputLimit / 3L, growth * input.horizon + budget.trend.error)
        return SelectionTargets(input, runway.toInt())
    }

    /** A local-only alternative can opt into exactly the production paid comparison. */
    suspend fun withHandoff(limits: SelectionTargets, offers: MaintenanceCandidates, local: Selection) =
        CarryForecast(limits.input).withHandoff(limits, offers, local)

    override fun review(input: ResourceSnapshot, base: RequestBudget, result: RequestBudget) =
        if (input.mode == SelectionMode.AUTOMATIC) CarryForecast(input).review(base, result)
        else acceptGenerated(input.mode, base, result)

    override fun acceptGenerated(mode: SelectionMode, base: RequestBudget, result: RequestBudget) = when (mode) {
        SelectionMode.AGENT -> result.fits && result.improves(base)
        SelectionMode.AUTOMATIC -> result.fits && result.improves(base)
        SelectionMode.HANDOFF -> result.localTokens < base.localTokens
        SelectionMode.MANUAL -> result.localTokens < base.localTokens
        SelectionMode.TRIM, SelectionMode.RECOVERY -> false
    }

    /** An idle user task, not a prediction. Use complete low-loss groups up to the
     * requested size; only the remeasured local history can justify one paid offer. */
    private suspend fun directed(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
        val input = limits.input
        require(!input.online && input.requested != null && !input.explicit)
        var local = offers.original
        fun need() = local.budget.localTokens.toLong() - limits.target
        val reason = if (limits.target > 0) "goal" else "manual"
        val groups = offers.trims().filter { !it.soft && it.savedTokens > 0 }.sortedBy { it.priority }.iterator()
        if (need() <= 0) return Selection(local, reason = "sufficient")
        while (groups.hasNext() && need() > 0) {
            val next = mutableListOf<TrimGroup>()
            var remaining = need()
            do {
                val group = groups.next()
                next += group
                remaining -= group.savedTokens
            } while (remaining > 0 && groups.hasNext())
            val tested = offers.trim(local, next) ?: break
            if (tested.budget.localTokens < local.budget.localTokens) local = tested
        }
        while (need() > 0 && input.canReuse && input.smart) {
            val tested = offers.reuse(local, false) ?: break
            if (tested.budget.localTokens >= local.budget.localTokens) break
            local = tested
        }
        if (need() > 0 && input.attachments) {
            val tested = offers.omit(local, need())
            if (tested.budget.localTokens < local.budget.localTokens) local = tested
        }
        if (need() <= 0) return Selection(local, reason = reason)
        val paid = if (input.smart && input.allowHandoff) offers.handoff(local, limits.target, false, false) else null
        val blocked = when {
            paid == null -> "no_safe_range"
            paid.netTokens <= 0 -> "not_worthwhile"
            paid.source != null && paid.source == input.lastUnproductive -> "same_source"
            else -> null
        }
        return Selection(local, paid.takeIf { blocked == null }, reason, skipped = blocked)
    }

    override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
        val input = limits.input
        if (input.automatic) return AutomaticSelection(limits, offers).choose()
        // Manual plans (including their idle previews) do not spend automatic preferences.
        if (input.directed) return directed(limits, offers)
        val original = offers.original
        val initial = original.budget
        val goal = input.requested != null
        val smart = input.smart
        fun unverified(now: RequestBudget): Boolean {
            if (!smart || goal) return false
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
        val groups = if (input.explicit || input.attachmentsOnly) emptyList() else offers.trims().sortedBy { it.priority }

        suspend fun trim() {
            val spare = smart && !goal && reason == null
            val all = !smart && !goal || spare
            val eligible = groups.filter {
                !it.soft && (!spare || it.redundant) && (!smart || it.savedTokens > 0 || local.budget.bodyBytes > local.budget.bodyLimit)
            }
            if (spare && !useful(eligible.sumOf { it.savedTokens })) return
            val remaining = eligible.iterator()
            val target = limits.target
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
                val discretionary = !goal
                if (smart && discretionary && !worthwhile(Comparison.TRIM_ESTIMATE, selected.sumOf { it.savedTokens })) break
                val tested = offers.trim(local, selected) ?: break
                if (smart && (input.canMeasure || !input.online)) {
                    val gain = before.localTokens.toLong() - tested.budget.localTokens
                    if (input.canMeasure && !tested.budget.improves(before) || discretionary && !worthwhile(Comparison.TRIM, gain) || spare && !useful(gain)) break
                }
                if (spare) reason = "redundancy"
                local = tested
                if (unverified(local.budget)) break
            }
        }
        trim()
        if (input.attachmentsOnly || input.attachments && (input.explicit || !smart && !goal ||
                !unverified(local.budget) && limits.pressure(local.budget) != null)) {
            local = offers.omit(local, if (!goal || input.explicit) null else local.budget.inputTokens.toLong() - limits.target)
        }
        if (smart && input.canReuse && !unverified(local.budget) && limits.pressure(local.budget) != null) {
            val before = local.budget
            val tested = offers.reuse(local, false)
            if (tested != null && tested.budget.improves(before) &&
                (goal || worthwhile(Comparison.REUSE, before.localTokens.toLong() - tested.budget.localTokens))) local = tested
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
            unverified(local.budget) && (pending != null || input.closedPhase) -> deferred = "unverified_input"
            smart && (pending != null || !goal && input.closedPhase) -> {
                val closed = pending == null
                if (closed && reason == null) reason = "closed_phase"
                paid = offers.handoff(local, limits.target, false, closed)
                if (paid != null && (paid.netTokens <= 0 || !worthwhile(Comparison.HANDOFF, paid.netTokens, paid.cost + paid.uncertainty))) {
                    deferred = "not_worthwhile"
                    paid = null
                }
                if (paid != null) {
                    if (closed) reason = "closed_phase"
                    attempted = paid.source
                    if (attempted != null && attempted == input.lastUnproductive) {
                        skipped = "same_source"
                        paid = null
                    }
                }
            }
        }
        if (input.mode != SelectionMode.AGENT) {
            if (paid == null && local === original && skipped == null) {
                skipped = deferred ?: if ((smart || goal) && reason == null) "sufficient" else "no_safe_range"
            }
            if (!smart) reason = if (goal) "goal" else "manual"
        }
        return Selection(local, paid, reason, deferred, skipped, attempted)
    }
}
