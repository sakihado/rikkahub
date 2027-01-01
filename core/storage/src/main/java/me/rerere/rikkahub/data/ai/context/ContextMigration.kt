package me.rerere.rikkahub.data.ai.context

import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.utils.JsonInstant

/** Only the empty legacy default means no declarations. Never rebind on a display projection. */
internal fun readContext(raw: String): ConversationContext = if (raw.isBlank()) {
    ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 2))
} else JsonInstant.decodeFromString<ConversationContext>(raw)
