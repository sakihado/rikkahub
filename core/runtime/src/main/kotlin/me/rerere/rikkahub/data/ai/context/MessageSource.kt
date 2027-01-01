package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UserOrigin
import me.rerere.rikkahub.data.model.ContextSource

/** Only legacy messages need part metadata. Neither a preset nor an unknown original
 * constitutes evidence of a personal decision or a diagnostic request. */
val UIMessage.userOrigin: UserOrigin?
    get() = when {
        role != MessageRole.USER -> null
        isNoticeOnly || isSynthetic -> UserOrigin.RUNTIME
        originalSite != null -> originalSite?.origin ?: UserOrigin.AUTHORED
        parts.any { it.metadata?.get("source") == kotlinx.serialization.json.JsonPrimitive("debug_send") } -> UserOrigin.DELEGATED
        else -> UserOrigin.USER
    }

fun UIMessage.bodySource() = ContextSource(id, -1, fingerprint(
    role.name + parts.indices.filter { parts[it] is UIMessagePart.Text }.joinToString(":") { blockVersion(it) },
))
