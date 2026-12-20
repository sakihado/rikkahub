package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.CancellationException
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.inspectHistoryTrim
import me.rerere.rikkahub.data.model.ConversationContext

internal data class PreparedContext(val request: StepRequest, val state: ConversationContext)

/** No session writes while planning. Only a successfully prepared candidate can be committed. */
internal class ContextManager(
    private val provider: ProviderSetting?,
    private val handoff: suspend (ContextProjection, String) -> String,
) {
    suspend fun compact(history: ContextHistory, keep: Int, instructions: String): ContextHistory {
        val count = ContextPlanner.compactableCount(history.active, keep)
        require(count > 0) { "No complete history range available for handoff" }
        val source = ContextProjection(history.checkpoint, history.active.take(count))
        return history.compacted(count, handoff(source, instructions))
    }

    suspend fun prepare(
        history: ContextHistory,
        onFailure: (Exception) -> Unit,
        project: suspend (ContextProjection) -> PreparedModelRequest,
    ): PreparedContext {
        val policy = history.state.policy
        var candidate = history
        var request = project(ContextProjection(candidate))
        if (ContextPlanner.needsMaintenance(policy, request.budget)) {
            val stats = candidate.active.inspectHistoryTrim(provider)
            val targets = ContextPlanner.trim(stats, policy.keepRecentAgentSteps)
            if (targets.isNotEmpty()) {
                candidate = candidate.trimmed(targets)
                request = project(ContextProjection(candidate))
            }
        }
        if (!ContextPlanner.needsMaintenance(policy, request.budget)) {
            request.budget.requireFits()
            return PreparedContext(request.step, candidate.state)
        }
        // Always prefer whole turns. If only the current turn remains, an append-only reply
        // can still hand off older completed tool batches without losing the user's request.
        val count = ContextPlanner.compactableCount(candidate.active, keep = 1)
        val batch = if (count == 0 && candidate.active.size == 2) ContextPlanner.completedPrefix(candidate) else null
        if (count > 0 || batch != null) {
            try {
                val compressed = if (batch == null) {
                    compact(candidate, keep = 1, instructions = "")
                } else {
                    val previous = candidate.checkpoint?.batch?.throughParts ?: 0
                    val prefix = candidate.active.last().parts.take(batch.throughParts - previous)
                    val reply = candidate.active.last().copy(parts = prefix, committedPartCount = prefix.size)
                    val source = ContextProjection(candidate.checkpoint, listOf(candidate.active.first(), reply))
                    val summary = handoff(source, "Summarize completed tool batches only. The current task continues.")
                    candidate.compacted(0, summary, batch)
                }
                val next = project(ContextProjection(compressed))
                if (next.budget.fits && (!request.budget.fits || next.budget.inputTokens < request.budget.inputTokens)) {
                    request = next
                    candidate = compressed
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!request.budget.fits) throw error
                onFailure(error)
            }
        }
        request.budget.requireFits()
        return PreparedContext(request.step, candidate.state)
    }
}

internal suspend fun ContextHistory.manualTrim(provider: ProviderSetting?, keep: Int): ContextHistory {
    val older = active.dropLast(keep.coerceAtLeast(0))
    val targets = older.inspectHistoryTrim(provider).steps.filterNot { it.trimmed }
    return if (targets.isEmpty()) this else trimmed(targets)
}
