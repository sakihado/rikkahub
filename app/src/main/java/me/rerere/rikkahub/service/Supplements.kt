package me.rerere.rikkahub.service

import me.rerere.ai.ui.AssistantStopReason
import me.rerere.rikkahub.data.ai.canStillCarryPending
import me.rerere.rikkahub.data.model.*

/** Transport state is not an assertion that the model read or adopted the input. Adopted
 * supplements are displayed in place in the transcript, not duplicated in this tray. */
internal enum class SupplementState { WAITING, PREPARING, SENDING, SENT, UNKNOWN, UNSENT }

internal data class SupplementItem(
    val input: HistoryInput,
    val state: SupplementState,
    val editable: PendingSupplement? = null,
)

internal fun Conversation.supplements(
    live: LiveSupplementStep? = null,
    generating: Boolean = false,
): List<SupplementItem> = buildList {
    val target = supplementTarget()
    for ((nodeIndex, node) in messageNodes.withIndex()) {
        val candidate = node.selectedCandidate ?: continue
        if (!candidate.isAnswer) continue
        val adopted = candidate.originals.filterIsInstance<ModelResponse>().mapTo(hashSetOf()) { it.stepId }
        val inputs = candidate.originals.filterIsInstance<HistoryInput>().associateBy { it.id }
        for (step in candidate.originals.filterIsInstance<ModelStep>()) {
            if (step.id in adopted || step.supplements.isEmpty()) continue
            val isLiveStep = target?.run?.id == step.executionId &&
                live != null && live.executionId == step.executionId && live.stepId == step.id
            val state = if (isLiveStep) {
                if (live.sending) SupplementState.SENDING else SupplementState.PREPARING
            } else when (candidate.delivery(step)) {
                InputDelivery.SENT -> SupplementState.SENT
                InputDelivery.UNKNOWN -> SupplementState.UNKNOWN
                InputDelivery.NOT_SENT -> if (target?.run?.id == step.executionId) SupplementState.PREPARING
                    else SupplementState.UNSENT
            }
            step.supplements.forEach { add(SupplementItem(inputs.getValue(it), state)) }
        }
        val canCarry = canStillCarryPending(nodeIndex, candidate)
        val transitionalApproval = generating &&
            candidate.settlement?.reason == AssistantStopReason.AWAITING_APPROVAL &&
            candidate.calls.values.none { it.isPending } &&
            candidate.execution?.let { it.conversationId == id && it.position == nodeIndex } == true &&
            !candidate.questionRemoved
        val activeRun = target?.run?.id
        for (pending in candidate.pending) {
            val ownsRun = !pending.returned && pending.executionId == candidate.execution?.id
            val liveOwned = ownsRun && pending.executionId == activeRun
            val editable = pending.takeIf { liveOwned && canCarry }
            val state = when {
                !ownsRun -> SupplementState.UNSENT
                !canCarry && !transitionalApproval -> SupplementState.UNSENT
                liveOwned && live != null && live.executionId == pending.executionId &&
                    pending.input.id in live.selectedIds -> SupplementState.PREPARING
                else -> SupplementState.WAITING
            }
            add(SupplementItem(pending.input, state, editable))
        }
    }
}
