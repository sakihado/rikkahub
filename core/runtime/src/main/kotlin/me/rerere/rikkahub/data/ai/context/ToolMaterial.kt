package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.DataAccess
import me.rerere.rikkahub.data.ai.tools.MemoryToolNames

/** Tool availability is not history visibility. These are the two independent data grants,
 * not the current model's function table or authorization to execute a past call again. */
internal fun DataAccess.withholds(part: UIMessagePart): Boolean {
    if (part !is UIMessagePart.Tool || !part.isLocallyOwned) return false
    return when (part.toolName) {
        in MemoryToolNames.ALL -> when {
            memorySource == null -> true
            part.materialSource != null -> part.materialSource != memorySource
            else -> part.executionScope !in legacyMemoryScopes
        }
        "recent_chats", "conversation_search", "conversation_read" -> historyScope == null
        else -> false
    }
}

/** Preserve indices, protocol IDs, result pairing and execution state. Never give a placeholder
 * to the executor or leave a path, archived output ref or nested attachment in the request. */
internal fun DataAccess.projectTools(message: UIMessage): UIMessage {
    if (message.parts.none(::withholds)) return message
    return message.copy(parts = message.parts.map { part ->
        if (part !is UIMessagePart.Tool || !withholds(part)) part else part.copy(
            input = "{}",
            output = if (part.isExecuted) listOf(UIMessagePart.Text("[Historical tool material no longer authorized.]"))
                else emptyList(),
        )
    })
}
