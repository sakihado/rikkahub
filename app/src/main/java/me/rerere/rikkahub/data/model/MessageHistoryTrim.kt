package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.ai.history.partRef
import me.rerere.rikkahub.data.ai.context.callId
import me.rerere.ai.ui.HistoryTrimMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata

/** Only presentation copies carry the flags consumed by the UI and the request renderer. */
internal fun UIMessage.markTrimmedOutputs(refs: List<TrimmedOutput>): UIMessage {
    if (refs.isEmpty()) return this
    val targets = refs.associateBy { it.partIndex }
    val counts = parts.mapNotNull { it.callId }.groupingBy { it }.eachCount()
    return copy(parts = parts.mapIndexed { index, part ->
        val ref = targets[index] ?: return@mapIndexed part
        if (ref.messageId != id) return@mapIndexed part
        val extra = HistoryTrimMetadata(trimmed = true, trimmedBytes = ref.bytes).toMetadata().toMutableMap()
        if (ref.toolCallId.isBlank() || counts[ref.toolCallId] != 1) {
            extra["context_ref"] = JsonPrimitive(partRef(id, index))
        }
        if (ref.foldCall) extra["fold_call"] = JsonPrimitive(true)
        val metadata = JsonObject(part.metadata.orEmpty() + extra)
        when (part) {
            is UIMessagePart.Tool -> if (part.toolCallId == ref.toolCallId) part.copy(metadata = metadata) else part
            is UIMessagePart.ServerTool -> if (part.toolCallId == ref.toolCallId) part.copy(metadata = metadata) else part
            else -> part
        }
    })
}
