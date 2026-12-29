package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.*

/** One immutable record per row, not a slice of HistoryDisplay. The active prefix, approval
 * receipts, recall and wire replay all address the same rows. No pending inbox or preview here. */
fun List<MessageNode>.contextMaterials(): List<UIMessage> = buildList {
    val selected = hashSetOf<kotlin.uuid.Uuid>()
    for (node in this@contextMaterials) {
        val candidate = node.selectedCandidate
        if (candidate == null) add(node.currentMessage)
        else {
            if (!candidate.isAnswer) selected += candidate.id
            addAll(candidate.originalRows(candidate.questionId in selected))
        }
    }
    if (selected.isNotEmpty()) require(mapTo(hashSetOf()) { it.id }.size == size) { "Ambiguous history original" }
}
