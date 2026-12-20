package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.HistoryTrimMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata

/** Only presentation copies carry the flags consumed by the UI and the request renderer. */
internal fun UIMessage.markTrimmedOutputs(refs: List<TrimmedOutput>): UIMessage {
    if (refs.isEmpty()) return this
    val targets = refs.associateBy { it.partIndex }
    return copy(parts = parts.mapIndexed { index, part ->
        val ref = targets[index] ?: return@mapIndexed part
        if (ref.messageId != id) return@mapIndexed part
        when (part) {
            is UIMessagePart.Tool -> if (part.toolCallId == ref.toolCallId) part.withHistoryTrim(ref.bytes) else part
            is UIMessagePart.ServerTool -> if (part.toolCallId == ref.toolCallId) part.withHistoryTrim(ref.bytes) else part
            else -> part
        }
    })
}

private fun UIMessagePart.Tool.withHistoryTrim(bytes: Long): UIMessagePart.Tool {
    val extra = HistoryTrimMetadata(trimmed = true, trimmedBytes = bytes).toMetadata()
    return copy(metadata = JsonObject(metadata.orEmpty() + extra))
}

private fun UIMessagePart.ServerTool.withHistoryTrim(bytes: Long): UIMessagePart.ServerTool {
    val extra = HistoryTrimMetadata(trimmed = true, trimmedBytes = bytes).toMetadata()
    return copy(metadata = JsonObject(metadata.orEmpty() + extra))
}
