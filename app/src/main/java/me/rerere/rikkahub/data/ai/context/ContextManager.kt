package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HistoryTrimStats
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.ai.util.inspectHistoryTrim
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.MaintenanceRecord
import me.rerere.rikkahub.data.model.withRecord

internal data class PreparedContext(
    val request: StepRequest,
    val budget: RequestBudget,
    val state: ConversationContext,
    val record: MaintenanceRecord? = null,
)

internal typealias ContextTrace = (String, Int) -> Unit
internal fun elapsed(start: Long) = (System.nanoTime() - start) / 1_000_000L

/** No session writes while planning. Only a successfully measured candidate can be committed. */
internal class ContextManager(
    private val provider: ProviderSetting?,
    private val trace: ContextTrace = { _, _ -> },
    private val manualModel: Model = Model(),
    private val validate: (ContextHistory) -> Unit = {},
    private val handoff: suspend (ContextProjection, String) -> String,
) {
    private suspend fun summarize(maintenance: MaintenancePlan): ContextHistory {
        val history = maintenance.candidate
        val plan = checkNotNull(maintenance.handoff)
        val automatic = maintenance.intent == MaintenanceIntent.SMART
        val start = System.nanoTime()
        trace("handoff_messages", plan.slices.size)
        trace("handoff_tools", plan.slices.sumOf { slice -> slice.parts.count { history.units(slice.messageId)[it].batch != null } })
        currentCoroutineContext().ensureActive()
        val result = try {
            handoff(plan.projection, plan.instructions)
        } finally {
            trace("handoff_ms", elapsed(start).toInt())
        }
        return history.compacted(plan.count, result, plan.batch, plan.slices, automatic, plan.inputTokens, elapsed(start))
    }

    suspend fun compact(
        history: ContextHistory,
        keep: Int,
        instructions: String,
        origin: MaintenanceOrigin = MaintenanceOrigin.USER,
    ): ContextHistory {
        val start = System.nanoTime()
        val plan = history.planMaintenance(origin, MaintenanceIntent.HANDOFF, provider, keep, instructions, manualModel)
        if (!plan.requiresModel) throw ContextStateException("NO_COMPACTABLE_HISTORY", "没有可安全交接的完整历史，检查保护项与保留范围")
        val before = ContextProjection(history).historyTokens()
        val protected = history.units.count { it.pinned || it.temporary }
        validate(history)
        val compacted = summarize(plan)
        currentCoroutineContext().ensureActive()
        val after = ContextProjection(compacted).historyTokens()
        return ContextHistory(
            compacted.original,
            compacted.state.withRecord(
                MaintenanceRecord(
                    time = System.currentTimeMillis(),
                    reason = "manual",
                    result = "handoff",
                    before = before,
                    after = after,
                    target = plan.window.target,
                    recentTokens = plan.window.recentTokens,
                    protectedCount = protected,
                    batches = plan.window.batches.size,
                    trimmed = 0,
                    elapsedMs = elapsed(start),
                ),
            ),
        )
    }

    suspend fun prepare(
        history: ContextHistory,
        onFailure: (Exception) -> Unit,
        previous: InputObservation? = null,
        project: suspend (ContextProjection) -> PreparedModelRequest,
    ): PreparedContext {
        val start = System.nanoTime()
        val policy = history.state.policy
        suspend fun measure(value: ContextHistory): PreparedModelRequest {
            val t = System.nanoTime()
            val prepared = project(ContextProjection(value))
            val budget = prepared.budget.forChat(policy.strictInputTokens, previous)
            trace("projection_ms", elapsed(t).toInt())
            return prepared.copy(budget = budget)
        }
        var request = measure(history)
        val initial = request.budget
        trace("initial_tokens", initial.inputTokens)
        trace("version", history.checkpoints.size)
        if (!ContextPlanner.needsMaintenance(policy, initial)) {
            validate(history)
            trace(if (policy.enabled) "below_threshold" else "disabled", initial.inputTokens)
            initial.requireFits()
            return PreparedContext(request.step, request.budget, history.state)
        }
        val plan = history.planMaintenance(
            MaintenanceOrigin.AUTOMATIC, MaintenanceIntent.SMART, provider,
            model = request.step.params.model, budget = initial, remeasure = ::measure, onFailure = onFailure,
        )
        val window = plan.window
        val reason = when {
            initial.bodyBytes > initial.bodyLimit -> "bytes"
            !initial.fits -> "window"
            else -> "threshold"
        }
        trace(reason, window.high)
        trace("target", window.target)
        trace("recent_tokens", window.recentTokens)
        trace("protected_batches", window.batches.size)
        val protected = history.units.count { it.pinned || it.temporary }
        trace("protected_units", protected)
        trace("candidate_groups", plan.candidateGroups)
        trace("after_trim", plan.afterTrim)
        if (plan.relaxed) trace("relax_soft_only", 1)
        validate(history)
        request = plan.measured ?: request
        var candidate = plan.candidate
        val trimmed = plan.targets.size
        var result = plan.skipReason ?: when {
            trimmed > 0 -> "trimmed"
            protected > 0 -> "protected"
            else -> "no_safe_range"
        }
        if (plan.requiresModel) {
            try {
                val compressed = summarize(plan)
                val next = measure(compressed)
                if (next.budget.fits && next.budget.improves(request.budget)) {
                    request = next
                    candidate = compressed
                    result = "handoff"
                } else result = "insufficient_gain"
            } catch (cancelled: CancellationException) {
                trace("cancelled", 1)
                throw cancelled
            } catch (error: Exception) {
                if (!request.budget.fits) throw error
                result = "handoff_failed"
                onFailure(error)
            }
        }
        currentCoroutineContext().ensureActive()
        trace("trimmed_results", trimmed)
        trace("net_tokens", initial.inputTokens - request.budget.inputTokens)
        trace(result, request.budget.inputTokens)
        request.budget.requireFits()
        return PreparedContext(request.step, request.budget, candidate.state, MaintenanceRecord(
            System.currentTimeMillis(), reason, result, initial.inputTokens, request.budget.inputTokens,
            window.target, window.recentTokens, protected, window.batches.size, trimmed, elapsed(start),
            plan.afterTrim, plan.candidateGroups, plan.relaxed, plan.attempted,
        ))
    }
}

/** Inspect canonical, marked parts once. A partial handoff must not renumber the surviving tools. */
internal suspend fun ContextHistory.trimStats(provider: ProviderSetting?) =
    modelBranch.map(::display).inspectHistoryTrim(provider) { id, index ->
        val unit = units(id)[index]
        !unit.covered && unit.part.recoverable
    }

internal suspend fun ContextHistory.trimCandidates(provider: ProviderSetting?) = trimCandidates(trimStats(provider))

/** Include completed, independently replayable large inputs even if the result itself was tiny. */
internal fun ContextHistory.trimCandidates(stats: HistoryTrimStats): List<TrimmableStepSize> {
    val measured = stats.steps.associateBy { it.messageId to it.partIndex }
    return units.mapNotNull { unit ->
        if (!unit.canTrim) return@mapNotNull null
        val basic = measured[unit.messageId to unit.index]
        if (!canFold(unit)) return@mapNotNull basic
        val tool = unit.part as UIMessagePart.Tool
        val bytes = tool.input.toByteArray().size.toLong()
        basic?.copy(savedBytes = basic.savedBytes + bytes) ?: TrimmableStepSize(
            unit.messageId, ids.indexOf(unit.messageId), unit.index, tool.toolCallId, tool.stepIndex,
            tool.toolName, 0, bytes - 512, false,
        )
    }
}

internal fun ContextHistory.netTokens(unit: ContextUnit): Int {
    val tool = unit.part as? UIMessagePart.Tool
    val cost = if (tool == null || canFold(unit)) unit.tokens else estimateParts(tool.output).toInt()
    return cost - 128
}

internal suspend fun ContextHistory.manualTrim(
    provider: ProviderSetting?,
    keep: Int,
    origin: MaintenanceOrigin = MaintenanceOrigin.USER,
): ContextHistory = planMaintenance(origin, MaintenanceIntent.TRIM_ONLY, provider, keep).candidate

/** Only the display row uses active message indices; part indices are always canonical. */
internal suspend fun ContextHistory.trimPreview(provider: ProviderSetting?, keep: Int = 0): HistoryTrimStats {
    val plan = planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, provider, keep)
    val positions = active.mapIndexed { index, message -> message.id to index }.toMap()
    val steps = plan.stats.steps.filter { it.trimmed } + plan.targets
    return plan.stats.copy(steps = steps.map { it.copy(messageIndex = positions.getValue(it.messageId)) })
}
