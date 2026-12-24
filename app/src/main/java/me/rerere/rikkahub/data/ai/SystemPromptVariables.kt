package me.rerere.rikkahub.data.ai

import android.os.Build
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.model.Assistant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.TimeZone

/** Immutable values for one turn. Only the chosen system prompt enters the single-pass renderer. */
internal class SystemPromptVariables(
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

    fun resolve(assistant: Assistant, conversationPrompt: String?, projectPrompt: String? = null): String {
        val source = assistant.systemPromptSource(conversationPrompt, projectPrompt)
        return TOKEN.replace(source) { match -> values[match.groupValues[1]] ?: match.value }
    }

    companion object {
        private val TOKEN = Regex("""(?<!\{)\{\{([a-z_]+)\}\}(?!\})""")

        fun capture(assistant: Assistant, model: Model, nickname: String): SystemPromptVariables {
            val locale = Locale.getDefault()
            val zone = TimeZone.getDefault()
            return SystemPromptVariables(
                character = assistant.name,
                modelName = model.displayName,
                date = LocalDate.now(zone.toZoneId()).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)),
                locale = locale.displayName,
                timezone = zone.displayName,
                deviceInfo = "${Build.BRAND} ${Build.MODEL}",
                systemVersion = "Android SDK v${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})",
                user = nickname,
            )
        }
    }
}

internal fun Assistant.systemPromptSource(conversationPrompt: String?, projectPrompt: String? = null): String {
    val base = conversationPrompt?.takeIf { allowConversationSystemPrompt && it.isNotBlank() } ?: systemPrompt
    if (projectPrompt.isNullOrBlank()) return base
    return if (base.isBlank()) projectPrompt else "$base\n\n$projectPrompt"
}
