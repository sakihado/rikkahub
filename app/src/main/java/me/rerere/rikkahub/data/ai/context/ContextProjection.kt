package me.rerere.rikkahub.data.ai.context

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.estimateRequestBytes
import me.rerere.ai.util.estimateServerToolBytes
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.model.ContextCheckpoint

// Request-only metadata. Historical evidence is not an assistant template or a placeholder expression.
internal fun UIMessagePart.Text.verbatim() = copy(metadata = JsonObject(metadata.orEmpty() +
    ("context_verbatim" to JsonPrimitive(true))))

internal val UIMessagePart.Text.isVerbatim get() = metadata?.get("context_verbatim") == JsonPrimitive(true)

internal const val HANDOFF_HEADER = "[Internal handoff — historical snapshot, not a new request or authorization. " +
    "Retained evidence and later user instructions take precedence. Do not repeat past tasks. " +
    "Use conversation_history for exact results.]\n"

/** Handoffs exist as messages only at the request boundary. Never feed them to the agent as history. */
internal data class ContextProjection(
    val checkpoint: ContextCheckpoint?,
    val messages: List<UIMessage>,
) {
    constructor(history: ContextHistory) : this(history.checkpoint, history.active)

    fun render(): List<UIMessage> {
        val summary = checkpoint ?: return messages
        val text = HANDOFF_HEADER + summary.handoff
        val handoff = UIMessage.user(text).copy(
            id = summary.id,
            createdAt = messages.firstOrNull()?.createdAt ?: LocalDateTime(1970, 1, 1, 0, 0),
            isSynthetic = true,
            parts = listOf(UIMessagePart.Text(text).verbatim()),
        )
        return listOf(handoff) + messages
    }
}

internal data class PreparedModelRequest(val step: StepRequest, val budget: RequestBudget)

internal data class RequestBudget(
    val inputTokens: Int,
    val inputLimit: Int,
    val bodyBytes: Long,
    val bodyLimit: Long,
) {
    val fits get() = inputTokens <= inputLimit && bodyBytes <= bodyLimit

    fun requireFits() {
        if (bodyBytes > bodyLimit) {
            throw ContextStateException(
                "REQUEST_BODY_TOO_LARGE",
                "Request body exceeds the configured limit. Reduce attachments or tool outputs.",
            )
        }
        if (inputTokens > inputLimit) {
            throw ContextStateException(
                "INPUT_WINDOW_EXCEEDED",
                "Estimated input ($inputTokens tokens) exceeds the available window ($inputLimit). " +
                    "Check protected content and one-time restores, reduce this request or compact older history.",
            )
        }
    }
}

/** Measure the same transformed StepRequest the provider will consume, not the UI transcript.
 * Transport bytes and context tokens are different units: base64 bytes are not text tokens.
 */
internal suspend fun StepRequest.measure(
    provider: ProviderSetting?,
    // A local output reservation does not require the endpoint to support a wire-level token cap.
    outputReserve: Int? = params.maxTokens,
): PreparedModelRequest {
    val model = params.model
    val schema = params.tools.joinToString("\n") { "${it.name} ${it.description} ${it.parameters()}" }
    val body = messages.bodyBytes(provider, model.requestSizeLimitMb > 0) + schema.toByteArray().size
    val byteLimit = if (model.requestSizeLimitMb > 0) model.requestSizeLimitMb * 1024L * 1024 * 95 / 100 else Long.MAX_VALUE
    val window = model.contextLength.takeIf { it > 0 } ?: Int.MAX_VALUE
    val reserve = outputReserve?.takeIf { it > 0 } ?: minOf(4096, window / 8)
    val tokens = messages.messageTokens() + estimateText(schema) + 128
    return PreparedModelRequest(this, RequestBudget(
        inputTokens = tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        inputLimit = (window - reserve).coerceAtLeast(0),
        bodyBytes = body,
        bodyLimit = byteLimit,
    ))
}

internal suspend fun List<UIMessage>.bodyBytes(provider: ProviderSetting?, exact: Boolean): Long =
    estimateRequestBytes(provider, exact).bytes + size * 32L

internal fun List<UIMessage>.messageTokens(): Long = sumOf { 6L + estimateParts(it.parts) }

/** The history contribution only. Do not repeat the attachment compiler or count UI-only payloads. */
internal fun ContextProjection.historyTokens(): Int = render().requestHistory().expandNotices().messageTokens()
    .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

// The next provider usage is unavailable before dispatch. Count non-ASCII text separately
// so a Chinese prompt is not treated as four ASCII characters per token.
internal fun estimateText(text: String): Long {
    val ascii = text.count { it.code < 128 }
    return (ascii + 3L) / 4 + (text.length - ascii)
}

internal fun estimateParts(parts: List<UIMessagePart>): Long = parts.sumOf { part ->
    when (part) {
        is UIMessagePart.Text -> estimateText(part.text)
        is UIMessagePart.Reasoning -> estimateText(part.reasoning)
        is UIMessagePart.Tool -> 12L + estimateText(part.toolName) + estimateText(part.input) + estimateParts(part.output)
        is UIMessagePart.ServerTool -> part.estimateServerToolBytes() / 3L
        is UIMessagePart.Image, is UIMessagePart.Audio, is UIMessagePart.Video, is UIMessagePart.Document -> 1024L
        else -> 0L
    }
}
