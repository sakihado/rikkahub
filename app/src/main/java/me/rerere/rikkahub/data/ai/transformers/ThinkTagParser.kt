package me.rerere.rikkahub.data.ai.transformers

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.time.Instant

/** Parse the current step's raw parts, never a previous preview. Native reasoning always wins. */
internal object ThinkTagParser {
    private val signed = setOf("signature", "thoughtSignature", "interactions_signature", "encrypted_content", "claude_redacted_data")

    fun parse(
        message: UIMessage,
        newPartsFrom: Int,
        now: Instant,
        finished: Boolean,
        zone: TimeZone = TimeZone.currentSystemDefault(),
    ): UIMessage {
        if (message.role != MessageRole.ASSISTANT || newPartsFrom >= message.parts.size) return message
        val current = message.parts.subList(newPartsFrom, message.parts.size)
        if (current.any { it is UIMessagePart.Reasoning }) {
            if (!finished || current.none { it is UIMessagePart.Reasoning && it.finishedAt == null }) return message
            return message.copy(parts = message.parts.mapIndexed { i, part ->
                if (i >= newPartsFrom && part is UIMessagePart.Reasoning && part.finishedAt == null) {
                    part.copy(finishedAt = now)
                } else part
            })
        }
        val index = current.indexOfFirst { it is UIMessagePart.Text && it.text.isNotBlank() }
        val part = current.getOrNull(index) as? UIMessagePart.Text ?: return message
        if (part.metadata?.keys?.any { it in signed } == true) return message
        val text = part.text.trimStart()
        if (!text.startsWith("<think>")) return message
        val end = text.indexOf("</think>", startIndex = 7)
        val thought = text.substring(7, if (end < 0) text.length else end)
        val reasoning = UIMessagePart.Reasoning(
            reasoning = thought.trim(),
            createdAt = message.createdAt.toInstant(zone),
            finishedAt = if (finished || end >= 0) now else null,
        )
        return message.copy(parts = message.parts.toMutableList().apply {
            this[newPartsFrom + index] = part.copy(text = if (end < 0) "" else text.substring(end + 8))
            add(newPartsFrom + index, reasoning)
        })
    }
}
