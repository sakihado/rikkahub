package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/** Public display boundary, in ORIGINAL part coordinates. Never expose ExecutionSource itself. */
@Serializable
data class ReplyMark(
    val start: Int,
    val label: String?,
    val after: AssistantStopReason? = null,
    val draft: Boolean = false,
)

private fun ModelSnapshot.label() = displayName.ifBlank { modelId }.trim()
internal fun ExecutionSource.label(): String = listOf(model.label(), providerName.trim())
    .filter { it.isNotBlank() }.joinToString(" · ")

/** Protocol ranges may split without a handover. Only mark real source changes and explicit
 * restarts. Walk boundaries, not tool payloads. Notices are runtime events, not a switch. */
internal fun UIMessage.replyMarks(): List<ReplyMark> {
    if (role != MessageRole.ASSISTANT || parts.isEmpty()) return emptyList()
    val end = (committedPartCount ?: parts.size).coerceIn(0, parts.size)
    val marks = mutableListOf<ReplyMark>()
    var previous: ExecutionSource? = null
    var cursor = 0
    fun begin(start: Int, source: ExecutionSource?, draft: Boolean = false) {
        val same = if (source == null) previous == null else previous?.sameTarget(source) == true
        if (marks.isNotEmpty() && !draft && same) return
        val legacy = legacyModelSnapshot?.label()?.takeIf { executionSegments.isEmpty() || start < executionSegments.first().start }
        marks += ReplyMark(start, source?.label() ?: legacy.takeUnless { draft }, draft = draft)
        previous = source
    }
    fun gap(until: Int) {
        for (i in cursor until until) if (parts[i] !is UIMessagePart.Notice && i !in supplementPartIndices) {
            begin(i, null)
            break
        }
    }
    for (segment in executionSegments) {
        if (segment.start < cursor || segment.start >= segment.endExclusive || segment.endExclusive > end) continue
        gap(segment.start)
        begin(segment.start, segment.source)
        cursor = segment.endExclusive
    }
    gap(end)
    if (end < parts.size) {
        val stopped = stopReason == AssistantStopReason.CANCELLED || stopReason == AssistantStopReason.ERROR ||
            stopReason == AssistantStopReason.TRUNCATED
        if (previewSource != null || stopped) begin(end, previewSource, draft = previewSource == null)
    }
    if (resumePoints.isEmpty()) return marks
    val result = mutableListOf<ReplyMark>()
    var point = 0
    marks.forEachIndexed { index, mark ->
        val next = marks.getOrNull(index + 1)?.start ?: parts.size
        result += mark
        while (point < resumePoints.size && resumePoints[point].throughParts < next) {
            val stop = resumePoints[point++]
            if (stop.throughParts < mark.start || mark.draft) continue
            if (stop.throughParts == mark.start) result.removeAt(result.lastIndex)
            result += mark.copy(start = stop.throughParts, after = stop.reason)
        }
    }
    return result
}

/** Plain replies keep the existing avatar without an extra row. */
internal fun UIMessage.visibleMarks() = replyMarks().let { marks ->
    if (marks.size == 1 && marks.first().after == null && !marks.first().draft) emptyList() else marks
}
