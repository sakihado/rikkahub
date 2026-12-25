package me.rerere.rikkahub.data.ai.history

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant

internal fun UIMessagePart.executionState(): String = when (this) {
    is UIMessagePart.ServerTool -> if (isFinished) status.name else "UNKNOWN"
    is UIMessagePart.Tool -> when {
        outcomeUnknown || isInterrupted -> "UNKNOWN"
        !isLocallyOwned -> "MIRROR"
        approvalState is ToolApprovalState.Denied -> "DENIED"
        approvalState == ToolApprovalState.Pending -> "PENDING"
        !isExecuted -> "UNFINISHED"
        else -> "RETURNED"
    }
    else -> error("Not a tool")
}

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
