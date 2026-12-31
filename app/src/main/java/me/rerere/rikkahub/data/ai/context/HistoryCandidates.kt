package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.CancellationException
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.util.AttachmentSize
import me.rerere.ai.util.HistoryTrimStats
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.rikkahub.data.ai.UnmeasuredAttachment

internal fun ContextHistory.resources(
    baseline: RequestBudget,
    mode: SelectionMode,
    options: MaintenanceOptions?,
    rejected: Boolean,
    canMeasure: Boolean = false,
    attachmentsOnly: Boolean = false,
    outlook: InputOutlook? = null,
    information: InformationPolicy = InformationPolicy.AGENT,
) = ResourceSnapshot(baseline, mode, state.policy.triggerTokens, options?.target(baseline.inputTokens), rejected,
    facts.running, work.phaseEnd != null, canMeasure, (canMeasure || options != null) &&
        (stages.any { !it.applied } || (mode == SelectionMode.AUTOMATIC || options?.intent?.directed == true) &&
            work.decisions.isNotEmpty() && work.phaseEnd != null),
    options?.includeAttachments == true, attachmentsOnly, state.lastUnproductiveSource, preview = options != null,
    targetPercent = state.policy.targetPercent, expansionPercent = state.policy.expansionPercent,
    allowHandoff = mode == SelectionMode.MANUAL || mode == SelectionMode.HANDOFF ||
        mode != SelectionMode.TRIM && state.policy.canHandoff,
    outlook = outlook, canRestore = state.trimmed.isNotEmpty() || stages.any { it.applied && it.reversible },
    redundancy = lazy { facts.hasRedundancy(information) }, directed = options?.intent?.directed == true)

/** One preparation owns the bindings. A policy can request a projection, not supply a history,
 * a provider or offsets. Reconstruct only from the exact offers issued in this preparation. */
internal class HistoryCandidates(
    private val window: ProtectionWindow,
    private val provider: ProviderSetting?,
    private val model: Model,
    private val params: TextGenerationParams,
    private val meter: RequestMeter,
    private val remeasure: (suspend (ContextHistory) -> PreparedModelRequest)?,
    private val instructions: String,
    private val range: HandoffRange?,
    private val onFailure: (Exception) -> Unit,
    private val policy: ResourcePolicy,
    override val observer: ContextResearch? = null,
    compiled: PreparedModelRequest? = null,
) : MaintenanceCandidates {
    private class View(
        val history: ContextHistory,
        val measured: PreparedModelRequest? = null,
        val targets: List<TrimmableStepSize> = emptyList(),
        val attachments: List<AttachmentSize> = emptyList(),
    )

    private val history = window.history
    private val input = window.resources
    private val replay by lazy { provider?.let { meter.replayTarget(it, params) } }
    private val tools = mutableMapOf<ContextHistory, EffectiveTools>()
    private val uses = mutableMapOf<ContextHistory, Map<Pair<kotlin.uuid.Uuid, Int>, Set<UseSignal>>>()
    private fun ContextHistory.effective(unit: ContextUnit): MaterialFact = facts.fact(
        unit, uses.getOrPut(this) { facts.signals(window.batches) }[unit.key].orEmpty(),
        tools.getOrPut(this) { EffectiveTools(this, replay) }, meter.files,
    )
    override val materials by lazy { history.units.map { history.effective(it) } }
    override val original = LocalOption(input.baseline)
    private val views = mutableMapOf(original to View(history, compiled))
    private val paid = mutableMapOf<HandoffOption, HandoffPlan>()
    private val groups = mutableMapOf<TrimGroup, List<TrimmableStepSize>>()
    private var stats: HistoryTrimStats? = null
    private var failure: String? = null
    private var inspected = false

    override suspend fun trims(): List<TrimGroup> {
        require(!input.explicit && !input.attachmentsOnly)
        if (!inspected) {
            inspected = true
            if (!input.directed && input.smart && history.units.none { it.canTrim && window.allows(it) &&
                    (input.emergency(input.baseline) || !window.soft(it.batch)) }) return emptyList()
            val sizes = history.trimStats(provider, params = params, meter = meter, includeSmall = input.directed)
            val compact = window.compactReads(provider, params, meter)
            val indexed = compact.flatten().mapTo(mutableSetOf()) { it.messageId }
            val regular = history.trimCandidates(sizes).filterNot { it.messageId in indexed }
            stats = if (indexed.isEmpty()) sizes else sizes.copy(
                steps = sizes.steps.filterNot { it.messageId in indexed } + compact.flatten(),
            )
            for (steps in compact + ContextPlanner.trim(window, regular)) {
                val units = steps.map { history.units(it.messageId)[it.partIndex] }
                val key = units.first().batch
                val soft = window.soft(key)
                if (soft && (key == window.latest || !input.emergency(input.baseline))) continue
                val changes = units.zip(steps) { unit, step ->
                    MaterialChange(history.effective(unit), when {
                        step.compact -> Presentation.COMPACT_INDEX
                        step.foldCall -> Presentation.SHORT_RECORD
                        else -> Presentation.RESULT_REFERENCE
                    })
                }
                val group = TrimGroup(changes, steps.sumOf { it.savedTokens }, steps.sumOf { it.savedBytes },
                    units.maxOf(window::material), units.all { window.redundant(it.batch) }, soft)
                groups[group] = steps
            }
        }
        return groups.keys.toList()
    }

    private suspend fun project(
        base: LocalOption,
        next: ContextHistory,
        changes: List<MaterialChange>,
        kind: Comparison? = null,
        targets: List<TrimmableStepSize> = emptyList(),
        attachments: List<AttachmentSize> = emptyList(),
    ): LocalOption? {
        val before = views.getValue(base)
        if (next === before.history) return base
        val measured = try {
            remeasure?.invoke(next)
        } catch (_: UnmeasuredAttachment) {
            if (kind != null) observer?.record { ResearchEvent.Candidate(kind, available = false) }
            return null // Never substitute arithmetic for an unmeasurable compiled request.
        }
        val budget = measured?.budget ?: if (!input.online) {
            input.baseline.copy(inputTokens = ContextProjection(next).historyTokens(provider, params, meter))
        } else {
            // Some callers only inspect the proposal. Such a projection cannot authorize dispatch.
            base.budget.copy(inputTokens = (base.budget.inputTokens - targets.sumOf { it.savedTokens }).coerceAtLeast(0).toInt(),
                bodyBytes = (base.budget.bodyBytes - targets.sumOf { it.savedBytes }).coerceAtLeast(0))
        }
        if (kind != null) observer?.record {
            ResearchEvent.Candidate(kind, budget.localTokens, budget.bodyBytes, available = true)
        }
        val option = LocalOption(budget, base.changes + changes)
        views[option] = View(next, measured, before.targets + targets, before.attachments + attachments)
        return option
    }

    override suspend fun trim(base: LocalOption, groups: List<TrimGroup>): LocalOption? {
        val view = views.getValue(base)
        require(!input.explicit && !input.attachmentsOnly && groups.isNotEmpty() && groups.distinct().size == groups.size)
        val targets = groups.flatMap { group ->
            require(!group.soft || input.emergency(base.budget))
            requireNotNull(this.groups[group]) { "Unknown or partial protocol group" }
        }
        require(targets.none { it in view.targets })
        require(targets.all { view.history.facts.trimAllowed(view.history.units(it.messageId)[it.partIndex], it.compact) })
        val next = view.history.trimmed(targets, manual = window.manual != null || input.mode == SelectionMode.TRIM)
        return project(base, next, groups.flatMap { it.changes }, Comparison.TRIM, targets)
    }

    override suspend fun omit(base: LocalOption, need: Long?): LocalOption {
        require(!input.online && (input.attachmentsOnly || input.attachments))
        val view = views.getValue(base)
        var remaining = need ?: Long.MAX_VALUE
        val available = window.attachmentTargets(provider, model, meter).takeWhile { item ->
            val select = remaining > 0L
            remaining -= history.units(item.messageId)[item.partIndex].tokens
            select
        }
        if (available.isEmpty()) return base
        val changes = available.map { MaterialChange(history.effective(history.units(it.messageId)[it.partIndex]), Presentation.OMITTED) }
        return checkNotNull(project(base, view.history.omitting(available), changes, attachments = available))
    }

    private fun changes(before: ContextHistory, next: ContextHistory) = before.units.mapNotNull { unit ->
        val updated = next.units(unit.messageId)[unit.index]
        if (unit.representation == updated.representation && unit.folded == updated.folded) null
        else MaterialChange(before.effective(unit), next.effective(updated).presentation)
    }

    override suspend fun reuse(base: LocalOption, borrow: Boolean): LocalOption? {
        require(input.smart && input.canReuse && (!borrow || input.emergency(base.budget)))
        val before = views.getValue(base).history
        if (input.directed) {
            // Reuse the exact opening before considering any lossy stage. Offer one
            // complete change at a time; the runtime checks the remaining need.
            val copy = before.reuseDecisions(window)
            if (copy !== before) {
                val tested = project(base, copy, changes(before, copy), Comparison.REUSE)
                if (tested != null && tested.budget.localTokens < base.budget.localTokens) return tested
            }
            for (stage in before.reusableStages(window, false)) {
                val next = before.collapse(stage)
                val tested = project(base, next, changes(before, next), Comparison.REUSE)
                if (tested != null && tested.budget.localTokens < base.budget.localTokens) return tested
            }
            return base
        }
        val stages = before.reuseStages(window, borrow)
        val next = if (input.mode == SelectionMode.AUTOMATIC) stages.reuseDecisions(window) else stages
        if (next === before) return base
        return project(base, next, changes(before, next), Comparison.REUSE)
    }

    override suspend fun restore(base: LocalOption, room: Int): LocalOption? {
        require(input.smart && !input.rejected && remeasure != null)
        val before = views.getValue(base).history
        val next = before.restoreActive(window, room, policy)
        if (next === before) return null
        return try {
            project(base, next, changes(before, next), Comparison.RESTORE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onFailure(error)
            null
        }
    }

    override suspend fun handoff(base: LocalOption, target: Int?, borrow: Boolean, closed: Boolean): HandoffOption? {
        require(input.allowHandoff)
        require(input.mode != SelectionMode.TRIM && input.mode != SelectionMode.RECOVERY && !input.rejected)
        require(!borrow || input.emergency(base.budget))
        val candidate = views.getValue(base).history
        val capacity = HandoffBudget(model, provider, base.budget.takeIf { target != null }, target ?: window.target,
            history.state.policy.strictInputTokens, params, meter, policy, directed = input.directed)
        val phase = if (closed) history.work.phaseEnd?.let { HandoffRange.Phase(it.branch.last()) } else null
        val plan = try {
            candidate.handoffPlan(window, explicit = input.explicit, relax = borrow, budget = capacity,
                instructions = instructions, range = range ?: phase)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (input.explicit || input.automatic && !base.budget.canSendChat) throw error
            if (input.directed && error is ContextStateException &&
                (error.budgetExceeded || error.errorCode == "HANDOFF_OUTPUT_LIMIT")) {
                failure = "handoff_budget"
            } else {
                failure = "handoff_failed"
                onFailure(error)
            }
            null
        }
        if (plan == null) {
            observer?.record { ResearchEvent.Candidate(Comparison.HANDOFF, available = false) }
            return null
        }
        // Changing intent, pressure or focus is not new evidence. Only an explicit user
        // confirmation may retry a previously unproductive handoff of the very same work.
        val source = if (input.mode == SelectionMode.HANDOFF) null else plan.evidenceSource(history) ?: return null
        val changes = plan.slices.flatMap { slice ->
            slice.parts.map { index -> MaterialChange(candidate.effective(candidate.units(slice.messageId)[index]), Presentation.COVERED) }
        }
        // Unpriced comparisons also need the exact position of the first compiled difference.
        // A marker is never offered for adoption and never goes to a provider.
        val prefix = if (input.automatic && base.budget.canSendChat && remeasure != null &&
            input.outlook?.compare(base.budget, base.budget)?.baseline?.reuse?.possible != null) {
            try {
                val marker = candidate.compacted(plan.count, "[proposed stage]", plan.batch, plan.slices,
                    automatic = true, offset = plan.offset, retained = plan.retained)
                remeasure.invoke(marker).budget.prefix
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = "handoff_failed"
                onFailure(error)
                return null
            }
        } else null
        val output = checkNotNull(plan.projection.summaryTarget)
        val offer = HandoffOption(base, changes, plan.estimatedNetTokens, plan.inputTokens.toLong() + output,
            capacity.canRelieveLimits(plan, base.budget), source, plan.inputTokens, output, prefix)
        observer?.record { ResearchEvent.Candidate(Comparison.HANDOFF, handoffNet = offer.netTokens,
            handoffCost = offer.cost, available = true, summaryInput = plan.inputTokens, summaryOutput = output) }
        paid[offer] = plan
        return offer
    }

    fun resolve(choice: Selection, origin: MaintenanceOrigin, intent: MaintenanceIntent): MaintenancePlan {
        val selected = choice.local
        val view = requireNotNull(views[selected]) { "Selection is not from this preparation" }
        val handoff = choice.handoff?.let {
            require(it.base === selected)
            requireNotNull(paid[it]) { "Unverified handoff" }
        }
        require(!input.explicit || handoff != null || selected === original)
        require(!input.canMeasure || selected === original || view.measured != null)
        val saved = input.baseline.localTokens.toLong() - selected.budget.localTokens
        val plan = MaintenancePlan(policy, choice, origin, intent, window, stats ?: HistoryTrimStats.Empty, view.targets,
            view.history, view.measured, handoff, saved + (handoff?.estimatedNetTokens ?: 0L), groups.size,
            selected.budget.localTokens, choice.relaxed, choice.attempted, failure ?: choice.skipped, view.attachments,
            choice.reason, choice.deferred, when {
                view.targets.isNotEmpty() -> TrimAvailability.SELECTED
                !inspected -> TrimAvailability.NOT_EXAMINED
                groups.isEmpty() -> TrimAvailability.NO_CANDIDATE
                else -> TrimAvailability.NOT_SELECTED
            }, if (window.manual == null) null else ManualInspection(window, view.history, groups, meter.replayTarget(provider, params)),
            observer)
        if (observer != null && inspected && window.evaluatedSignals.isNotEmpty()) {
            val marked = window.evaluatedSignals.filterValues { UseSignal.PROCESSED in it }.keys
            if (marked.isNotEmpty()) {
                val selectedKeys = view.targets.mapTo(hashSetOf()) { it.messageId to it.partIndex }
                val offeredKeys = groups.values.asSequence().flatten().mapTo(hashSetOf()) { it.messageId to it.partIndex }
                for (key in marked) observer.record {
                    val status = when (key) {
                        in selectedKeys -> MarkStatus.SELECTED
                        in offeredKeys -> MarkStatus.CANDIDATE
                        else -> MarkStatus.HELD
                    }
                    ResearchEvent.Processed(key.first, key.second, status)
                }
            }
        }
        observer?.choice(plan, if (stats != null) groups.keys.sumOf { it.savedTokens } else null)
        return plan
    }
}
