package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.HistoryTrimMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.ai.history.historyRef

/** Only presentation copies carry the flags consumed by the UI and the request renderer. */
internal fun UIMessage.markTrimmedOutputs(refs: List<TrimmedOutput>): UIMessage {
    if (refs.isEmpty()) return this
    val targets = refs.associateBy { it.partIndex }
    return copy(parts = parts.mapIndexed { index, part ->
        val ref = targets[index] ?: return@mapIndexed part
        if (ref.messageId != id) return@mapIndexed part
        val extra = HistoryTrimMetadata(trimmed = true, trimmedBytes = ref.bytes).toMetadata().toMutableMap()
        // Bind the original version before adding presentation flags or projecting a partial reply.
        extra["context_ref"] = JsonPrimitive(historyRef(id, part))
        if (ref.foldCall) extra["fold_call"] = JsonPrimitive(true)
        val metadata = JsonObject(part.metadata.orEmpty() + extra)
        when (part) {
            is UIMessagePart.Tool -> if (part.toolCallId == ref.toolCallId) part.copy(metadata = metadata) else part
            is UIMessagePart.ServerTool -> if (part.toolCallId == ref.toolCallId) part.copy(metadata = metadata) else part
            else -> part
        }
    })
}
