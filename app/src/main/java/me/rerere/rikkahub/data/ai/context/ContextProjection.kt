package me.rerere.rikkahub.data.ai.context

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.requestNote
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.estimateRequestBytes
import me.rerere.ai.util.estimateTextTokens
import me.rerere.ai.util.historyPayloads
import me.rerere.rikkahub.data.ai.isPrefill
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.model.ContextCheckpoint
import me.rerere.rikkahub.utils.JsonInstant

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
    private val summaryText: String? = checkpoint?.handoff,
) {
    constructor(history: ContextHistory, compactionResult: String? = null) : this(
        history.appliedCheckpoint, history.withWorkSnapshot(compactionResult), history.handoffText(),
    )

    fun render(): List<UIMessage> {
        val summary = checkpoint ?: return messages
        val text = HANDOFF_HEADER + checkNotNull(summaryText)
        val handoff = UIMessage.user(text).copy(
            id = summary.id,
            createdAt = messages.firstOrNull()?.createdAt ?: LocalDateTime(1970, 1, 1, 0, 0),
            isSynthetic = true,
            parts = listOf(UIMessagePart.Text(text).verbatim().from(ProjectedText.SUMMARY)),
        )
        return listOf(handoff) + messages
    }
}

/** Append at the last change, not at every new question. Never insert inside a signed tool batch. */
private fun ContextHistory.withWorkSnapshot(compactionResult: String?): List<UIMessage> {
    if (work.agreement == null && work.anchor == null && compactionResult == null) return active
    val notes = mutableMapOf<Int, UIMessage>()
    fun insert(anchor: UIMessage?, kind: String, text: String?) {
        if (text == null) return
        val origin = anchor ?: branch.firstOrNull() ?: return
        val after = if (anchor == null) 0 else active.indexOfLast { position(it) <= position(anchor) } + 1
        val at = if (after == active.size && active.lastOrNull()?.isPrefill() == true) after - 1 else after
        val content = notes[at]?.let { it.bodyText + "\n" + text } ?: text
        val note = UIMessagePart.Text(content).verbatim().from(ProjectedText.MOVING_NOTE)
        notes[at] = origin.requestNote(kind, content).copy(parts = listOf(note))
    }
    // Agent progress must not move the stable user agreement down the transcript on every update.
    insert(byId[work.agreement?.branch?.lastOrNull()], "agreement", work.prompt(agent = false))
    insert(byId[work.anchor], "session", work.prompt(user = false))
    if (compactionResult != null) {
        val status = when (compactionResult) {
            "handoff" -> "completed; earlier work handed off."
            "disabled" -> "skipped; maintenance disabled."
            "same_source" -> "skipped; no new evidence since the last attempt."
            "no_safe_range" -> "skipped; no safe completed range outside protected or recent work."
            "handoff_budget" -> "skipped; the handoff would exceed a request limit."
            else -> "failed; no usable summary returned. No new handoff was applied."
        }
        insert(modelBranch.lastOrNull(), "compaction", "[request_compaction: $status Continue the original task; do not repeat on the same material.]")
    }
    if (notes.isEmpty()) return active
    return active.toMutableList().apply { for (at in notes.keys.sortedDescending()) add(at, notes.getValue(at)) }
}

internal data class PreparedModelRequest(val step: StepRequest, val budget: RequestBudget)

internal data class RequestBudget(
    val inputTokens: Int,
    val inputLimit: Int,
    val bodyBytes: Long,
    val bodyLimit: Long,
    val capacity: InputCapacity? = null,
    val costs: InputCosts? = null,
    val prefix: InputPrefix? = null,
    val reportedBase: Int? = null,
    val trend: InputTrend = InputTrend(),
    val restored: Boolean = false,
) {
    val inputBasis get() = when {
        restored -> "last_usage"
        reportedBase != null -> "live_usage"
        else -> "local"
    }
    // Compare two alternative projections in the same units, even when only one has an exact usage anchor.
    val localTokens get() = costs?.total?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: inputTokens
    val fits get() = inputTokens <= inputLimit && bodyBytes <= bodyLimit

    fun requireFits() {
        if (bodyBytes > bodyLimit) {
            throw ContextStateException(
                "REQUEST_BODY_TOO_LARGE",
                "Estimated body ($bodyBytes bytes) exceeds the request budget ($bodyLimit bytes). " +
                    "Reduce attachments or tool outputs.",
            )
        }
        requireAvailableInput(inputTokens, inputLimit)
    }
}

internal fun requireAvailableInput(input: Int, limit: Int?) {
    if (limit != null && input > limit) throw ContextStateException(
        "INPUT_WINDOW_EXCEEDED",
        "Estimated input ($input tokens) exceeds the input budget ($limit) by ${input - limit}. " +
            "Check protected content and one-time restores, reduce this request or compact older history.",
    )
}

/** Measure the same transformed StepRequest the provider will consume, not the UI transcript.
 * Transport bytes and context tokens are different units: base64 bytes are not text tokens.
 */
internal suspend fun StepRequest.measure(
    provider: ProviderSetting?,
    // A local output reservation does not require the endpoint to support a wire-level token cap.
    outputReserve: Int? = params.maxTokens,
    strictInputTokens: Int? = null,
    trackPrefix: Boolean = false,
): PreparedModelRequest {
    val model = params.model
    val capabilities = ProviderCapabilities.resolve(provider, model)
    val functions = params.tools.takeIf { ModelAbility.TOOL in model.abilities }.orEmpty()
    val schema = buildString {
        for (tool in functions) {
            append(JsonPrimitive(tool.name)).append(' ').append(JsonPrimitive(tool.description)).append(' ')
            appendLine(JsonInstant.encodeToString(tool.parameters()))
        }
        if (capabilities.allowsBuiltInTools(functions.isNotEmpty()) &&
            (provider !is ProviderSetting.OpenAI || provider.useResponseApi)) {
            model.tools.forEach { appendLine(it) }
        }
    }
    var opaqueBytes = 0L
    val payload = messages.payloads(provider, capabilities.pdf) { opaqueBytes += it }
    val body = opaqueBytes + payload.bodyBytes(provider, model.requestSizeLimitMb > 0) + schema.toByteArray().size +
        params.customBody.sumOf { it.key.toByteArray().size.toLong() + it.value.toString().toByteArray().size + 4 }
    val byteLimit = if (model.requestSizeLimitMb > 0) model.requestSizeLimitMb * 1024L * 1024 * 95 / 100 else Long.MAX_VALUE
    val capacity = model.inputCapacity(outputReserve, strictInputTokens)
    val costs = payload.inputCosts(schema)
    return PreparedModelRequest(this, RequestBudget(
        inputTokens = costs.total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        inputLimit = capacity.available,
        bodyBytes = body,
        bodyLimit = byteLimit,
        capacity = capacity,
        costs = costs,
        prefix = if (trackPrefix && provider != null && costs.mediaMargin == 0L) inputPrefix(provider, schema) else null,
    ))
}

internal suspend fun List<UIMessage>.bodyBytes(provider: ProviderSetting?, exact: Boolean): Long =
    estimateRequestBytes(provider, exact).bytes + size * 32L

internal fun List<UIMessage>.messageTokens(): Long = sumOf { 6L + estimateParts(it.parts) }

/** The history contribution only. Do not repeat the attachment compiler or count UI-only payloads. */
internal fun ContextProjection.historyTokens(provider: ProviderSetting? = null): Int = render().requestHistory().expandNotices()
    .sumOf { 6L + estimateParts(it.historyPayloads(provider)) }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

// The next provider usage is unavailable before dispatch. Count non-ASCII text separately
// so a Chinese prompt is not treated as four ASCII characters per token.
internal fun estimateText(text: String): Long = estimateTextTokens(text)
