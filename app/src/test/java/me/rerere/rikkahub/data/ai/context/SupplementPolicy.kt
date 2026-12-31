package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.ContextSource

/** B2 candidates. Independent eligibility and timing experiments; never compose the two. */
internal enum class Arm { F, C, PLUS, USE, EDGE, HOLD, MERGE, STOCK, RENT }

internal class SupplementPolicy(
    private val arm: Arm, private val rates: RequestRates?, window: MainInputWindow,
) : ResourcePolicy by WorkloadPolicy {
    private val fixed = ScreeningPolicy(if (arm == Arm.EDGE) Rule.EDGE else Rule.F, rates) { window.samples }
    private lateinit var history: ContextHistory
    private var stock = emptySet<ContextSource>()
    private var carry = 0.0
    var previousPrefix: Int? = null
    private var held = false
    val qualified get() = fixed.qualified || held || comparison != "-"
    var actual = ""
        private set
    var scans = 0
        private set
    var comparison = "-"
        private set

    fun bind(current: ContextHistory) {
        held = false
        history = current
        actual = arm.name
        comparison = "-"
    }

    // Use the host's validated successful history-read signals, not a future probe or a
    // filename. A single read never restores a folded item. Only extend existing residence.
    private fun extraHold(groups: List<TrimGroup>): List<TrimGroup> {
        val facts = history.facts
        val timeline = facts.timeline
        val fourth = timeline.getOrNull(timeline.size - 4)
        val recent = if (arm == Arm.USE) {
            val keys = timeline.takeLast(6).filter { key ->
                // Derived receipts live in groups, NOT the subset of foldable evidence.
                facts.groups[key].orEmpty().any { (it.part as? UIMessagePart.Tool)?.toolName == "conversation_history" }
            }
            scans += keys.size
            // Each distinct batch can contribute at most one use of a given source.
            keys.map { facts.signals(setOf(it)).filterValues { signals -> UseSignal.RECALLED in signals }.keys }
        } else emptyList()
        return groups.filterNot { group ->
            !group.redundant && group.priority == MaterialUse.ORDINARY && group.changes.any { change ->
                val item = change.from
                if (arm == Arm.PLUS) item.batch == fourth
                else recent.count { (item.source.messageId to item.source.index) in it } >= 2
            }
        }
    }

    override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
        val base = offers.original
        val before = base.budget
        val input = limits.input
        if (arm == Arm.C) return WorkloadPolicy.choose(limits, offers)
        if (arm in listOf(Arm.F, Arm.EDGE, Arm.PLUS, Arm.USE)) {
            // Filter only after the shared safety gate. C06 receives the original pool on fallback.
            val chosen = fixed.screen(limits, offers) { groups ->
                if (arm == Arm.PLUS || arm == Arm.USE) {
                    extraHold(groups).also { kept ->
                        held = groups.any { !it.soft && it.savedTokens > 0 && it !in kept }
                    }
                } else groups
            }
            fixed.fallback?.let { actual = "C:$it" }
            return chosen
        }
        val oldStock = stock
        val paid = carry
        stock = emptySet()
        carry = 0.0
        val reason = fallbackReason(limits, offers) ?: limits.pressure(before)
        if (reason != null) {
            actual = "C:$reason"
            return WorkloadPolicy.choose(limits, offers)
        }
        if (arm == Arm.HOLD) return Selection(base)
        val outlook = checkNotNull(input.outlook)
        if (arm == Arm.MERGE) {
            // A pure append needs neither a trim scan nor a trial. Compare actual ordered
            // boundaries, not just the calibration digest, previous read amount or TTL.
            val last = previousPrefix ?: return Selection(base)
            val common = outlook.compare(before, before).baseline.reuse.common ?: return Selection(base)
            if (common >= last) return Selection(base)
        }
        if (!input.hasRedundancy) return Selection(base)
        // Narrow common pool for all timing arms. No generic history, prose or single
        // member of a mixed batch. Never count the size of an archive as a potential gain.
        val all = offers.trims().filter { group ->
            !group.soft && group.redundant && group.savedTokens > 0 && group.changes.all { (item, _) ->
                item.batch != null && item.recoverable && item.protections.isEmpty() && item.previous == null &&
                    UseSignal.PROCESSED in item.signals && item.carriesResult
            }
        }
        if (all.isEmpty()) return Selection(base)
        val key = all.flatMapTo(mutableSetOf()) { group -> group.changes.map { it.from.source } }
        val trial = offers.trim(base, all) ?: return Selection(base)
        val after = trial.budget
        val net = before.localTokens - after.localTokens
        if (net <= 0 || !after.fits) return Selection(base)
        val change = outlook.compare(before, after)
        val p0 = change.baseline.reuse.common
        val p1 = change.selected.reuse.common
        val loss = if (p0 != null && p1 != null) (p0 - p1).coerceAtLeast(0) else null
        val prior = if (key == oldStock && loss != null) paid else 0.0
        comparison = "$net@$p0/$p1:${prior.toLong()}"
        val take = when (arm) {
            Arm.MERGE -> loss == 0
            Arm.STOCK -> net >= 8192
            Arm.RENT -> {
                // One unchanged cohort. Unknown prices: compare token work only. With the
                // fixture quote, use read price for carry and the write premium for rebuilding.
                val rent = net * (rates?.cacheRead ?: 1.0)
                val rebuild = loss?.let { (it - net).coerceAtLeast(0) *
                    (if (rates == null) 1.0 else checkNotNull(rates.cacheWrite) - checkNotNull(rates.cacheRead)) }
                if (rebuild != null && prior > 0 && prior >= rebuild) true else {
                    stock = key
                    carry = prior + rent
                    false
                }
            }
            else -> error("not a timing arm")
        }
        return if (take) Selection(trial, reason = "redundancy") else Selection(base)
    }
}
