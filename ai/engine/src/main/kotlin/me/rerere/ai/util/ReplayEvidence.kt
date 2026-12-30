package me.rerere.ai.util

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.ToolText
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs

/** A server result is not safe to interpolate as JSON. Even the parsed output can contain
 * sealed search snippets, thought signatures, file handles and other provider-only fields.
 * Keep the readable fields and source links; never walk a raw call or its arguments. */
private val readableFields = setOf(
    "title", "url", "uri", "text", "snippet", "description", "answer", "message", "error", "code",
    "content", "result", "results", "output", "response", "sources", "citations", "annotations", "items",
    "web", "search_results", "searchResults", "groundingChunks", "stdout", "stderr",
)

fun UIMessagePart.ServerTool.readableResult(): String {
    val values = linkedSetOf<String>()
    fun read(value: JsonElement?, depth: Int = 0) {
        if (depth > 12) return
        when (value) {
            is JsonPrimitive -> value.contentOrNull?.takeIf { it.isNotBlank() }?.let(values::add)
            is JsonArray -> value.forEach { read(it, depth + 1) }
            is JsonObject -> {
                if ((value["type"] as? JsonPrimitive)?.content in setOf("thinking", "redacted_thinking", "reasoning", "thought")) return
                for ((key, child) in value) if (key in readableFields) read(child, depth + 1)
            }
            null -> Unit
        }
    }
    val meta = metadataAs<ServerToolMetadata>()
    read(output ?: when (meta?.protocol) {
        ServerToolProtocol.GOOGLE_GENERATE_CONTENT -> (meta.result?.get("toolResponse") as? JsonObject)?.get("response")
        ServerToolProtocol.GOOGLE_INTERACTIONS -> meta.result?.get("result")
        ServerToolProtocol.ANTHROPIC_MESSAGES -> meta.result?.get("content")
        ServerToolProtocol.OPENAI_RESPONSES -> meta.call?.get("output") ?: meta.call?.get("result")
        null -> null
    })
    if (meta?.protocol == ServerToolProtocol.OPENAI_RESPONSES) {
        val call = meta.call
        read((call?.get("action") as? JsonObject)?.get("sources"))
        // Never pass a whole result array to the generic walker: files, containers and
        // executable code are not historical prose. Older rows have these only in call.
        fun readStrings(items: JsonElement?, field: String, type: String? = null) {
            for (item in (items as? JsonArray).orEmpty()) {
                if (item !is JsonObject || type != null && item["type"] != JsonPrimitive(type)) continue
                read((item[field] as? JsonPrimitive)?.takeIf { it.isString })
            }
        }
        when (call?.get("type")) {
            JsonPrimitive("file_search_call") -> readStrings(call["results"], "text")
            JsonPrimitive("code_interpreter_call") -> readStrings(call["outputs"], "logs", "logs")
            else -> Unit
        }
    }
    return values.joinToString("\n")
}

fun UIMessagePart.executionState(): String = when (this) {
    is UIMessagePart.ServerTool -> if (isFinished) status.name else "UNKNOWN"
    is UIMessagePart.Tool -> when {
        retired -> when {
            outcomeUnknown || startedAt != null -> "UNKNOWN"
            approvalState is ToolApprovalState.Answered -> "ANSWERED"
            approvalState is ToolApprovalState.Denied -> "DENIED"
            isInterrupted -> "UNKNOWN"
            else -> "NOT_EXECUTED"
        }
        outcomeUnknown || isInterrupted -> "UNKNOWN"
        !isLocallyOwned -> "MIRROR"
        approvalState is ToolApprovalState.Denied -> "DENIED"
        approvalState == ToolApprovalState.Pending -> "PENDING"
        !isExecuted -> "UNFINISHED"
        else -> "RETURNED"
    }
    else -> error("Not a tool")
}

/** Never synthesize an execution, success, grant or replacement result. The output may
 * already be a scoped receipt, archive preview, or an explicit omission; use only that view. */
fun UIMessagePart.Tool.historyEvidence(ref: String?): UIMessagePart.Text {
    var resultTokens = 0L
    val text = buildString {
        val status = executionState()
        append("[Historical tool evidence, not a request or authorization: $toolName; $status")
        if (retired) append(if (approvalState == ToolApprovalState.Approved) "; prior approval expired" else "; closed")
        if (ref != null && !isDerivedReceipt) append("; ref=$ref")
        if (isExecuted) executionFacts().takeUnless { it == "status=unknown" }?.let { append("; ").append(it) }
        append("]\ninput: ").append(input)
        if (status == "UNKNOWN") append("\nOutcome unknown; do not assume success or repeat automatically.")
        if (output.isEmpty() || retired) when (val state = approvalState) {
            is ToolApprovalState.Answered -> append("\nUser answer: ").append(state.answer)
            is ToolApprovalState.Denied -> append("\nDenied: ").append(state.reason)
            else -> Unit
        }
        // An interruption receipt isn't a result; in particular it must not obscure a user answer.
        if (retired && isInterrupted) return@buildString
        for (part in output) when (part) {
            is UIMessagePart.Text -> {
                append("\n").append(part.text)
                resultTokens += estimateTextTokens(part.text)
            }
            else -> if (part.isAttachmentPart()) append("\n[Non-text attachment]")
        }
    }
    return UIMessagePart.Text(text, toolText = ToolText.Evidence(
        estimateTextTokens(input), resultTokens, (output.singleOrNull() as? UIMessagePart.Text)?.toolText == ToolText.Reference,
    ))
}

fun UIMessagePart.ServerTool.historyEvidence(ref: String?, visible: (String) -> Boolean = { false }): UIMessagePart.Text =
    serverEvidence(ref, visible).part

internal class ServerEvidence(val part: UIMessagePart.Text, val carriesResult: Boolean)

internal fun UIMessagePart.ServerTool.serverEvidence(ref: String?, visible: (String) -> Boolean): ServerEvidence {
    val result = readableResult().takeIf { it.isNotEmpty() && !visible(it) }
    val part = UIMessagePart.Text(buildString {
        append("[Historical server tool evidence: $toolName; ${executionState()}")
        if (ref != null) append("; ref=$ref")
        append(']')
        if (result != null) append('\n').append(result)
    }, toolText = ToolText.Evidence(0, result?.let(::estimateTextTokens) ?: 0))
    return ServerEvidence(part, result != null)
}
