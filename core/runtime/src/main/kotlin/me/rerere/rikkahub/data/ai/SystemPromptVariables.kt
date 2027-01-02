package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.ConversationRole

/** Immutable values for one turn. Only the chosen system prompt enters the single-pass renderer. */
class SystemPromptVariables(
    character: String,
    modelName: String,
    date: String,
    locale: String,
    timezone: String,
    deviceInfo: String,
    systemVersion: String,
    user: String,
) {
    private val values = mapOf(
        "char" to character.ifBlank { "assistant" },
        "model_name" to modelName,
        "cur_date" to date,
        "locale" to locale,
        "timezone" to timezone,
        "device_info" to deviceInfo,
        "system_version" to systemVersion,
        "user" to user.ifBlank { "user" },
    )

    fun resolve(role: ConversationRole, conversationPrompt: String?, projectPrompt: String? = null): String {
        val source = role.systemPromptSource(conversationPrompt, projectPrompt)
        return TOKEN.replace(source) { match -> values[match.groupValues[1]] ?: match.value }
    }

    companion object {
        private val TOKEN = Regex("""(?<!\{)\{\{([a-z_]+)\}\}(?!\})""")
    }
}

fun ConversationRole.systemPromptSource(conversationPrompt: String?, projectPrompt: String? = null): String {
    val base = conversationPrompt?.takeIf { it.isNotBlank() } ?: systemPrompt
    if (projectPrompt.isNullOrBlank()) return base
    return if (base.isBlank()) projectPrompt else "$base\n\n$projectPrompt"
}
