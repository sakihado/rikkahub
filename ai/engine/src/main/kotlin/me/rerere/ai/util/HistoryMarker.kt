package me.rerere.ai.util

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart

/** Bounded, explicit result fields only. Do not infer success from a return or parse console prose. */
fun structuredFacts(text: String): String {
    if (!text.trimStart().startsWith('{')) return ""
    val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return ""
    return listOf("status", "success", "exitCode", "timedOut", "error", "reason", "startLine", "endLine", "hasMore",
        "sizeBytes", "replacements", "path", "fileName", "taskId", "task_id")
        .mapNotNull { key ->
            (obj[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { "$key=${it.take(160)}" }
        }.joinToString("; ").take(512)
}

fun UIMessagePart.executionFacts(): String = when (this) {
    is UIMessagePart.ServerTool -> "status=${status.name}"
    is UIMessagePart.Tool -> if (outcomeUnknown || isInterrupted) "status=unknown" else {
        val text = output.firstOrNull() as? UIMessagePart.Text
        (text?.metadata?.get("execution_facts") as? JsonPrimitive)?.content?.take(512)
            ?: text?.let { structuredFacts(it.text) }?.ifBlank { "status=unknown" } ?: "status=unknown"
    }
    else -> ""
}

/** 提取工具入参里的核心标识（如 path / command / query），让占位文本保留操作线索 */
fun UIMessagePart.toolBriefHint(): String {
    val obj: JsonObject = when (this) {
        is UIMessagePart.Tool -> runCatching { inputAsJson().jsonObject }.getOrNull()
        is UIMessagePart.ServerTool -> (input as? JsonObject)
        else -> null
    } ?: return ""

    val candidate = listOf("path", "query", "url", "command", "pattern", "q", "file_path")
        .firstNotNullOfOrNull { key ->
            obj[key]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
                ?.takeIf { it.isNotBlank() }
        } ?: return ""

    val singleLine = candidate.replace('\n', ' ').trim()
    return if (singleLine.length > 80) singleLine.take(77) + "..." else singleLine
}

// The real alias is bound by the app before projection. A sizing-only alias has exactly its ASCII width.
internal const val SIZING_REF = "t:00000000000000000000"

internal fun UIMessagePart.historyMarker(fallback: (UIMessagePart) -> String): String {
    val ref = (metadata?.get("context_ref") as? JsonPrimitive)?.content ?: fallback(this)
    val facts = executionFacts()
    val hint = toolBriefHint().takeIf { it.isNotEmpty() && it !in facts }?.let { " ($it)" }.orEmpty()
    val name = when (this) {
        is UIMessagePart.Tool -> toolName
        is UIMessagePart.ServerTool -> toolName.ifBlank { "server_tool" }
        else -> error("Not a tool")
    }
    return "[Historical $name$hint; $facts; ref=$ref]"
}
