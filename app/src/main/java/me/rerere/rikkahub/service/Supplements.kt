package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.*

/** Transport state is not an assertion that the model read or adopted the input. Adopted
 * supplements are displayed in place in the transcript, not duplicated in this tray. */
internal enum class SupplementState { WAITING, PREPARING, SENT, UNKNOWN, UNSENT }

internal data class SupplementItem(
    val input: HistoryInput,
    val state: SupplementState,
    val editable: PendingSupplement? = null,
)

internal fun Conversation.supplements(): List<SupplementItem> = buildList {
    val target = supplementTarget()
    for (node in messageNodes) {
        val candidate = node.selectedCandidate ?: continue
        if (!candidate.isAnswer) continue
        val adopted = candidate.originals.filterIsInstance<ModelResponse>().mapTo(hashSetOf()) { it.stepId }
        val inputs = candidate.originals.filterIsInstance<HistoryInput>().associateBy { it.id }
        for (step in candidate.originals.filterIsInstance<ModelStep>()) {
            if (step.id in adopted || step.supplements.isEmpty()) continue
            val state = when (candidate.delivery(step)) {
                InputDelivery.SENT -> SupplementState.SENT
                InputDelivery.UNKNOWN -> SupplementState.UNKNOWN
                InputDelivery.NOT_SENT -> if (target?.run?.id == step.executionId) SupplementState.PREPARING
                    else SupplementState.UNSENT
            }
            step.supplements.forEach { add(SupplementItem(inputs.getValue(it), state)) }
        }
        for (pending in candidate.pending) {
            val editable = pending.takeIf { !it.returned && it.executionId == target?.run?.id }
            add(SupplementItem(pending.input, if (pending.returned) SupplementState.UNSENT else SupplementState.WAITING, editable))
        }
    }
}
