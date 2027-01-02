package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.ToolText
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.projectParts
import me.rerere.rikkahub.data.model.CoveredSlice
import kotlin.uuid.Uuid

/** Only complete, adjacent, read-only responses share a locator. The lookup table is
 * derived from the currently authorized originals, never stored in the model prompt. */
class RoutineIndex internal constructor(val slices: List<CoveredSlice>, val ref: String) {
    val count = slices.sumOf { it.parts.size }
    val first = slices.first().messageId
    val text = "[Historical: $count reads/queries. If available: conversation_history search(stage=$ref)]"
    fun marker(row: UIMessage): UIMessage {
        require(row.id == first)
        return row.projectParts(listOf(UIMessagePart.Text(text, toolText = ToolText.Index).from(ProjectedText.REFERENCE))) { null }
    }
}

/** Use the uncollapsed path, including gaps: a supplement, notice, other candidate,
 * missing response, or protected sibling always ends a run, even with identical IDs. */
fun List<UIMessage>.routineIndexes(allowed: (Uuid, Int) -> Boolean): List<RoutineIndex> = buildList {
    val run = mutableListOf<UIMessage>()
    fun flush() {
        if (run.sumOf { it.parts.size } >= 2) {
            val identity = buildString {
                for (row in run) append(row.id).append(':').append(row.version()).append(';')
            }
            add(RoutineIndex(run.map { CoveredSlice(it.id, it.parts.indices.toList()) }, "g:${fingerprint(identity).take(20)}"))
        }
        run.clear()
    }
    for (row in this@routineIndexes) {
        val site = row.originalSite
        val prior = run.lastOrNull()
        if (prior != null && (site?.candidateId != prior.originalSite?.candidateId ||
                site?.replayGroup != prior.originalSite?.replayGroup || row.stepCount != (prior.stepCount ?: 0) + 1)) flush()
        if (site?.stepId == null || row.parts.isEmpty() || !row.parts.indices.all { i ->
                val call = row.parts[i] as? UIMessagePart.Tool
                call != null && i in site.successfulCalls && allowed(row.id, i) && call.routineResult()
            }) flush() else run.add(row)
    }
    flush()
}
