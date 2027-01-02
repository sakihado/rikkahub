package me.rerere.rikkahub.data.ai

import android.os.Build
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.TimeZone
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.model.ConversationRole

internal fun androidPrompt(role: ConversationRole, model: Model, nickname: String): SystemPromptVariables {
    val locale = Locale.getDefault()
    val zone = TimeZone.getDefault()
    return SystemPromptVariables(
        character = role.name,
        modelName = model.displayName,
        date = LocalDate.now(zone.toZoneId()).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)),
        locale = locale.displayName,
        timezone = zone.displayName,
        deviceInfo = "${Build.BRAND} ${Build.MODEL}",
        systemVersion = "Android SDK v${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})",
        user = nickname,
    )
}
