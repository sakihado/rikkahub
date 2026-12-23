package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.CancellationException
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.ai.util.HistoryTrimStats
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
    private val handoff: suspend (ContextProjection, String) -> String,
) {
    private suspend fun summarize(history: ContextHistory, plan: HandoffPlan, automatic: Boolean): ContextHistory {
        val start = System.nanoTime()
        trace("handoff_messages", plan.slices.size)
        trace("handoff_tools", plan.slices.sumOf { slice -> slice.parts.count { history.units(slice.messageId)[it].batch != null } })
        val result = try {
            handoff(plan.projection, plan.instructions)
        } finally {
            trace("handoff_ms", elapsed(start).toInt())
        }
        return history.compacted(plan.count, result, plan.batch, plan.slices, automatic, plan.inputTokens, elapsed(start))
    }

    suspend fun compact(history: ContextHistory, keep: Int, instructions: String): ContextHistory {
        val start = System.nanoTime()
        val plan = history.handoffPlan(null, keep, budget = HandoffBudget(manualModel, provider), instructions = instructions)
            ?: throw ContextStateException("NO_COMPACTABLE_HISTORY", "没有可安全交接的完整历史，检查保护项与保留范围")
        val before = ContextProjection(history).historyTokens()
        val protected = history.units.count { it.pinned || it.temporary }
        val compacted = summarize(history, plan, false)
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
                    target = 0,
                    recentTokens = 0,
                    protectedCount = protected,
                    batches = 0,
                    trimmed = 0,
                    elapsedMs = elapsed(start),
                ),
            ),
        )
    }

    suspend fun prepare(
        history: ContextHistory,
        onFailure: (Exception) -> Unit,
        project: suspend (ContextProjection) -> PreparedModelRequest,
    ): PreparedContext {
        val start = System.nanoTime()
        val policy = history.state.policy
        var candidate = history
        suspend fun measure(value: ContextHistory): PreparedModelRequest {
            val t = System.nanoTime()
            return project(ContextProjection(value)).also { trace("projection_ms", elapsed(t).toInt()) }
        }
        var request = measure(candidate)
        val initial = request.budget
        trace("initial_tokens", initial.inputTokens)
        trace("version", history.checkpoints.size)
        if (!ContextPlanner.needsMaintenance(policy, initial)) {
            trace(if (policy.enabled) "below_threshold" else "disabled", initial.inputTokens)
            initial.requireFits()
            return PreparedContext(request.step, request.budget, candidate.state)
        }
        val window = ProtectionWindow(history, initial)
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
        val choices = history.trimCandidates(provider).groupBy { history.units(it.messageId)[it.partIndex].batch }
        trace("candidate_groups", choices.size)
        var trimmed = 0
        var relaxed = false
        var attempted: String? = null
        suspend fun trim(soft: Boolean) {
            val groups = choices.filterKeys { (it in window.batches) == soft }.values.iterator()
            while (groups.hasNext() && (request.budget.inputTokens > window.target || !request.budget.fits)) {
                val targets = mutableListOf<TrimmableStepSize>()
                var tokens = request.budget.inputTokens - window.target
                var bytes = request.budget.bodyBytes - request.budget.bodyLimit
                do {
                    for (item in groups.next()) {
                        val unit = history.units(item.messageId)[item.partIndex]
                        if (soft && unit.batch == window.batches.lastOrNull() && unit.messageId == history.modelBranch.lastOrNull()?.id) continue
                        val gain = history.netTokens(unit)
                        if (gain <= 0 && bytes <= 0) continue
                        tokens -= gain
                        bytes -= item.savedBytes
                        targets += item
                    }
                } while (groups.hasNext() && (tokens > 0 || bytes > 0))
                if (targets.isEmpty()) break
                val next = candidate.trimmed(targets)
                val measured = measure(next)
                if (!measured.budget.improves(request.budget)) break
                request = measured
                candidate = next
                trimmed += targets.size
                if (soft && request.budget.fits) break
            }
        }
        trim(false)
        val afterTrim = request.budget.inputTokens
        trace("after_trim", afterTrim)
        var result = if (trimmed > 0) "trimmed" else "no_safe_range"
        if (window.needsHandoffAfterTrim(request.budget)) {
            // Local preflight may also fail (e.g. missing archived media). Apply the same fallback as generation.
            try {
                fun budget() = HandoffBudget(request.step.params.model, provider, candidate.checkpoint, request.budget, window.target)
                val normal = budget()
                var plan = candidate.handoffPlan(window, budget = normal)
                if (!request.budget.fits && (plan == null || !normal.canRelieveLimits(plan, request.budget))) {
                    relaxed = true
                    trace("relax_soft_only", 1)
                    trim(true)
                    // Restore normal protection as soon as the emergency trim clears the hard limit.
                    plan = if (window.needsHandoffAfterTrim(request.budget)) {
                        candidate.handoffPlan(window, relax = !request.budget.fits, budget = budget())
                    } else null
                    if (trimmed > 0) result = "trimmed"
                }
                if (plan != null) {
                    attempted = fingerprint(plan.projection.messages.joinToString { "${it.id}:${it.version()}" } +
                        candidate.checkpoint?.handoff + window.high)
                    val previous = history.state.lastUnproductiveSource
                    if (request.budget.fits && previous == attempted) {
                        result = "same_source"
                        plan = null
                    }
                }
                if (plan != null) {
                    val compressed = summarize(candidate, plan, true)
                    val next = measure(compressed)
                    if (next.budget.fits && next.budget.improves(request.budget)) {
                        request = next
                        candidate = compressed
                        result = "handoff"
                    } else result = "insufficient_gain"
                } else if (protected > 0 && trimmed == 0 && attempted == null) result = "protected"
            } catch (cancelled: CancellationException) {
                trace("cancelled", 1)
                throw cancelled
            } catch (error: Exception) {
                trace("handoff_failed", 1)
                if (!request.budget.fits) throw error
                result = "handoff_failed"
                onFailure(error)
            }
        }
        trace("trimmed_results", trimmed)
        trace("net_tokens", initial.inputTokens - request.budget.inputTokens)
        trace(result, request.budget.inputTokens)
        request.budget.requireFits()
        return PreparedContext(request.step, request.budget, candidate.state, MaintenanceRecord(
            System.currentTimeMillis(), reason, result, initial.inputTokens, request.budget.inputTokens,
            window.target, window.recentTokens, protected, window.batches.size, trimmed, elapsed(start),
            afterTrim, choices.size, relaxed, attempted,
        ))
    }
}

private fun RequestBudget.improves(previous: RequestBudget) =
    if (previous.bodyBytes > previous.bodyLimit) bodyBytes < previous.bodyBytes else inputTokens < previous.inputTokens

/** Include completed, independently replayable large inputs even if the result itself was tiny. */
internal suspend fun ContextHistory.trimCandidates(provider: ProviderSetting?): List<TrimmableStepSize> {
    val measured = modelBranch.inspectHistoryTrim(provider).steps.associateBy { it.messageId to it.partIndex }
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

internal suspend fun ContextHistory.manualTrim(provider: ProviderSetting?, keep: Int): ContextHistory {
    val ids = active.dropLast(keep.coerceAtLeast(0)).mapTo(mutableSetOf()) { it.id }
    val targets = trimCandidates(provider).filter { it.messageId in ids && netTokens(units(it.messageId)[it.partIndex]) > 0 }
    return trimmed(targets, manual = true)
}

/** The file picker shows the same legal candidates and active message coordinates as manualTrim. */
internal suspend fun ContextHistory.trimPreview(provider: ProviderSetting?): HistoryTrimStats {
    val positions = active.mapIndexed { index, message -> message.id to index }.toMap()
    val current = active.inspectHistoryTrim(provider)
    val available = trimCandidates(provider).mapNotNull { step ->
        positions[step.messageId]?.takeIf { netTokens(units(step.messageId)[step.partIndex]) > 0 }
            ?.let { step.copy(messageIndex = it) }
    }
    return current.copy(steps = current.steps.filter { it.trimmed } + available)
}
