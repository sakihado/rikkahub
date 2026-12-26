package me.rerere.rikkahub.data.ai.context

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.requestNote
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.AndroidRequestFiles
import me.rerere.ai.util.estimateTextTokens
import me.rerere.ai.util.measurementPayload
import me.rerere.ai.util.replayTarget
import me.rerere.ai.util.project
import me.rerere.ai.util.requestBodyLimitBytes
import me.rerere.rikkahub.data.ai.isPrefill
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
    val ignoredInput: Int? = null,
    val newMedia: Boolean = prefix?.media?.isNotEmpty() == true,
) {
    val inputBasis get() = when {
        ignoredInput != null -> "usage_outlier"
        restored -> "last_usage"
        reportedBase != null -> "live_usage"
        else -> "local"
    }
    // Compare two alternative projections in the same units, even when only one has an exact usage anchor.
    val localTokens get() = costs?.total?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: inputTokens
    val fits get() = inputTokens <= inputLimit && bodyBytes <= bodyLimit

    // Only chat can ask the provider to decide a speculative window overrun. Summaries and
    // subagents have separate budgets; explicit channel, strict and transport limits always apply.
    val chatSendLimit get() = capacity?.chatSendLimit ?: inputLimit
    val canSendChat get() = inputTokens <= chatSendLimit && bodyBytes <= bodyLimit

    fun requireFits() = requireWithin(inputLimit)
    fun requireChatFits() = requireWithin(chatSendLimit)

    private fun requireWithin(limit: Int) {
        if (bodyBytes > bodyLimit) {
            throw ContextStateException(
                "REQUEST_BODY_TOO_LARGE",
                "Estimated body ($bodyBytes bytes) exceeds the request budget ($bodyLimit bytes). " +
                    "Reduce attachments or tool outputs.",
            )
        }
        requireAvailableInput(inputTokens, limit)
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
    val target = provider.replayTarget(params)
    val projected = target.project(messages)
    val request = if (projected === messages) this else copy(messages = projected)
    val payload = request.measurementPayload(target)
    val body = payload.bodyBytes(AndroidRequestFiles, model.requestSizeLimitMb > 0)
    val capacity = model.inputCapacity(outputReserve, strictInputTokens)
    val costs = payload.messages.inputCosts(payload.schema)
    return PreparedModelRequest(request, RequestBudget(
        inputTokens = costs.total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        inputLimit = capacity.available,
        bodyBytes = body,
        bodyLimit = model.requestBodyLimitBytes,
        capacity = capacity,
        costs = costs,
        prefix = if (trackPrefix && provider != null) request.inputPrefix(provider, payload) else null,
    ))
}

internal fun List<UIMessage>.messageTokens(): Long = sumOf { 6L + estimateParts(it.parts) }

/** The history contribution only. Do not repeat the attachment compiler or count UI-only payloads. */
internal fun ContextProjection.historyTokens(provider: ProviderSetting? = null, params: TextGenerationParams? = null): Int {
    val target = provider.replayTarget(params)
    return render().requestHistory().expandNotices().measurementPayload(target).messages.messageTokens()
        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

// The next provider usage is unavailable before dispatch. Count non-ASCII text separately
// so a Chinese prompt is not treated as four ASCII characters per token.
internal fun estimateText(text: String): Long = estimateTextTokens(text)
