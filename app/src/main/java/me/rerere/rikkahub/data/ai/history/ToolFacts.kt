package me.rerere.rikkahub.data.ai.history

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

internal fun partRef(id: Uuid, index: Int) = "history://message/$id/part/$index"

/** Bounded, explicit result fields only. Do not infer success from a return or parse console prose. */
internal fun structuredFacts(text: String): String {
    if (!text.trimStart().startsWith('{')) return ""
    val obj = runCatching { JsonInstant.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return ""
    return listOf("status", "success", "exitCode", "timedOut", "error", "reason", "path", "fileName", "taskId", "task_id")
        .mapNotNull { key ->
            (obj[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { "$key=${it.take(160)}" }
        }.joinToString("; ").take(512)
}

internal fun UIMessagePart.executionFacts(): String = when (this) {
    is UIMessagePart.ServerTool -> "status=${status.name}"
    is UIMessagePart.Tool -> if (outcomeUnknown || isInterrupted) "status=unknown" else {
        val text = output.firstOrNull() as? UIMessagePart.Text
        (text?.metadata?.get("execution_facts") as? JsonPrimitive)?.content
            ?: text?.let { structuredFacts(it.text) }?.ifBlank { "status=unknown" } ?: "status=unknown"
    }
    else -> ""
}
