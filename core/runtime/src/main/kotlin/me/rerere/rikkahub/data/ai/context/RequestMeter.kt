package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.ui.ReplayQuestion
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.AttachmentSize
import me.rerere.ai.util.HistoryTrimStats
import me.rerere.ai.util.ReplayTarget
import me.rerere.ai.util.RequestFiles
import me.rerere.ai.util.RequestSizeEstimate
import me.rerere.ai.util.estimateRequestBytes
import me.rerere.ai.util.inspectHistoryTrim
import me.rerere.ai.util.listAttachments
import me.rerere.ai.util.measurementPayload
import me.rerere.ai.util.project
import me.rerere.ai.util.requestBodyLimitBytes
import kotlin.uuid.Uuid

private val HANDOFF_RESERVED_KEYS = setOf(
    "tools", "tool_choice", "toolchoice", "toolconfig", "functions", "function_call", "parallel_tool_calls",
    "max_tokens", "max_completion_tokens", "max_output_tokens", "messages", "input", "contents",
    "stream", "stream_options",
)

/**
 * Distinct accounting scopes that must never masquerade as one another:
 * - [COMPILED_REQUEST]: Full compiled chat/subagent request (system prompt, memory, workspace, tools,
 *   converted attachments, visible history).
 * - [TOOLLESS_SUMMARY]: Independent toolless compression/handoff request with its own output reserve
 *   and filtered custom body (never carries chat tool definitions or built-in search).
 * - [IDLE_HISTORY]: History-only local estimate without system prompt, tool definitions, workspace,
 *   OCR, visual book rendering, or remote upload.
 */
enum class MeasurementScope {
    COMPILED_REQUEST,
    TOOLLESS_SUMMARY,
    IDLE_HISTORY,
}

data class PreparedModelRequest(
    val step: StepRequest,
    val budget: RequestBudget,
    // Preparation-local input for a final, request-only note. Not for dispatch: a target
    // can drop signed parts, downgrade tools or add a continuation during measurement.
    val beforeReplay: StepRequest = step,
)

data class SliceMeasurement(val tokens: Long, val bytes: Long)

data class RequestBudget(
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
    val scope: MeasurementScope = MeasurementScope.COMPILED_REQUEST,
    val comparison: InputComparison? = null,
    // Transient dispatch guard, never part of a persisted usage observation.
    internal val localMedia: Map<String, String?> = emptyMap(),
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

    /** Recheck the selected projection, not the last alternative examined by the planner. */
    fun requireDispatch(files: RequestFiles, strict: Int?) {
        when (scope) {
            MeasurementScope.COMPILED_REQUEST -> requireChatFits()
            MeasurementScope.TOOLLESS_SUMMARY -> requireFits()
            MeasurementScope.IDLE_HISTORY -> error("An idle history estimate cannot authorize dispatch")
        }
        requireAvailableInput(inputTokens, strict)
        if (localMedia.any { (uri, revision) -> files.mediaRevision(uri) != revision }) {
            throw ContextStateException("STALE_INPUT_MEDIA", "附件在请求准备期间已更改，请重新发送")
        }
    }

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

fun requireAvailableInput(input: Int, limit: Int?) {
    if (limit != null && input > limit) throw ContextStateException(
        "INPUT_WINDOW_EXCEEDED",
        "Estimated input ($input tokens) exceeds the input budget ($limit) by ${input - limit}. " +
            "Check protected content and one-time restores, reduce this request or compact older history.",
    )
}

fun RequestBudget.improves(previous: RequestBudget): Boolean {
    if (previous.canSendChat && !canSendChat || previous.fits && !fits) return false
    return if (previous.bodyBytes > previous.bodyLimit) bodyBytes < previous.bodyBytes else localTokens < previous.localTokens
}

/**
 * Strip chat tools and reserved keys so planning and dispatch measure the exact same toolless
 * summary parameters. A local output reservation stays separate from wire-level `maxTokens` on
 * OpenAI-compatible gateways that reject an added cap.
 */
fun TextGenerationParams.summaryCap(provider: ProviderSetting?): Int? {
    val configured = maxTokens?.takeIf { it > 0 }
    if (configured == null && ProviderCapabilities.resolve(provider, model).openAiHandoff) return null
    return minOf(configured ?: Int.MAX_VALUE, model.compressionReserve())
}

private fun TextGenerationParams.forToollessCompression(provider: ProviderSetting?): Pair<TextGenerationParams, Int> {
    val reserve = model.compressionReserve()
    val params = copy(
        model = model.copy(tools = emptySet()),
        tools = emptyList(),
        builtInTools = emptySet(),
        maxTokens = summaryCap(provider),
        // OFF would explicitly send effort=none, which some reasoning models reject.
        reasoningLevel = ReasoningLevel.AUTO,
        customBody = customBody.filterNot { it.key.lowercase() in HANDOFF_RESERVED_KEYS },
    )
    return params to reserve
}

/**
 * Replaceable measurement entry point shared by live generation, toolless summaries, and idle previews.
 *
 * Keeps concrete protocol adapters (`:ai`) and platform filesystem/image inspection out of runtime
 * context decisions. Implementations must never trigger paid OCR, remote uploads, model calls, or
 * real tool execution during measurement.
 */
interface RequestMeter {
    val files: RequestFiles

    fun replayTarget(provider: ProviderSetting?, params: TextGenerationParams? = null): ReplayTarget

    /** Measure a compiled chat or subagent StepRequest against the target's real protocol and file facts. */
    suspend fun measureStep(
        step: StepRequest,
        provider: ProviderSetting?,
        outputReserve: Int? = step.params.maxTokens,
        strictInputTokens: Int? = null,
        trackPrefix: Boolean = false,
        scope: MeasurementScope = MeasurementScope.COMPILED_REQUEST,
    ): PreparedModelRequest

    /** Build and measure an independent toolless compression/handoff request. Never carries chat tools. */
    suspend fun prepareCompressionStep(
        messages: List<UIMessage>,
        base: TextGenerationParams,
        provider: ProviderSetting?,
        strictInputTokens: Int? = null,
    ): PreparedModelRequest

    /** Idle history-only token estimate (no system prompt, tool definitions, workspace, OCR, or upload). */
    fun historyTokens(
        renderedHistory: List<UIMessage>,
        provider: ProviderSetting? = null,
        params: TextGenerationParams? = null,
    ): Int

    /** Idle history-only byte estimate (no OCR or remote upload). */
    suspend fun estimateHistoryBytes(
        renderedHistory: List<UIMessage>,
        provider: ProviderSetting? = null,
        params: TextGenerationParams? = null,
        exact: Boolean = false,
    ): RequestSizeEstimate

    /** Protocol-aware tool payload inspection for trim planning and single-message commands. */
    suspend fun inspectTrim(
        messages: List<UIMessage>,
        provider: ProviderSetting?,
        params: TextGenerationParams? = null,
        original: (UIMessage) -> UIMessage = { it },
        includeSmall: Boolean = false,
        allowFold: (Uuid, Int) -> Boolean = { _, _ -> true },
        include: (Uuid, Int) -> Boolean = { _, _ -> true },
    ): HistoryTrimStats

    /** Idle attachment listing and size estimate (never runs OCR, extraction, or visual book rendering). */
    suspend fun listAttachments(
        messages: List<UIMessage>,
        provider: ProviderSetting?,
        include: (Uuid, Int) -> Boolean = { _, _ -> true },
    ): List<AttachmentSize>

    /** Measure a candidate handoff slice under the same replay target and local file facts. */
    suspend fun measureSlice(
        slice: List<UIMessage>,
        replay: ReplayTarget,
        precedingUser: ReplayQuestion?,
        partial: Boolean,
        includeBytes: Boolean,
    ): SliceMeasurement?

    companion object {
        fun create(
            resolveReplay: (ProviderSetting?, TextGenerationParams?) -> ReplayTarget,
            files: RequestFiles,
        ): RequestMeter = EngineRequestMeter(resolveReplay, files)

        /**
         * Pure-engine meter valid ONLY when `provider == null` and no local filesystem access is needed.
         * Fails fast if given a concrete [ProviderSetting] so callers cannot silently bypass protocol
         * rules (Google signature origins, Responses overrides, Chat reasoning indices).
         */
        val PROVIDERLESS: RequestMeter = create(
            resolveReplay = { provider, params ->
                require(provider == null) {
                    "Provider-specific measurement requires a host-assembled RequestMeter, not RequestMeter.PROVIDERLESS"
                }
                ReplayTarget(
                    provider = null,
                    params = params,
                    googleOrigin = { error("No provider") },
                    generationOverrides = { JsonObject(emptyMap()) },
                    nativeServer = { _, _, _ -> false },
                    chatReasoningIndices = { emptySet() },
                    openRouterDetails = { false },
                )
            },
            files = RequestFiles.NONE,
        )
    }
}

/** Measure the same transformed StepRequest the provider will consume, not the UI transcript.
 * Transport bytes and context tokens are different units: base64 bytes are not text tokens.
 */
suspend fun StepRequest.measure(
    provider: ProviderSetting?,
    // A local output reservation does not require the endpoint to support a wire-level token cap.
    outputReserve: Int? = params.maxTokens,
    strictInputTokens: Int? = null,
    trackPrefix: Boolean = false,
    meter: RequestMeter = RequestMeter.PROVIDERLESS,
): PreparedModelRequest = meter.measureStep(
    step = this,
    provider = provider,
    outputReserve = outputReserve,
    strictInputTokens = strictInputTokens,
    trackPrefix = trackPrefix,
    scope = MeasurementScope.COMPILED_REQUEST,
)

private class EngineRequestMeter(
    private val resolveReplay: (ProviderSetting?, TextGenerationParams?) -> ReplayTarget,
    override val files: RequestFiles,
) : RequestMeter {
    override fun replayTarget(provider: ProviderSetting?, params: TextGenerationParams?): ReplayTarget =
        resolveReplay(provider, params)

    override suspend fun measureStep(
        step: StepRequest,
        provider: ProviderSetting?,
        outputReserve: Int?,
        strictInputTokens: Int?,
        trackPrefix: Boolean,
        scope: MeasurementScope,
    ): PreparedModelRequest {
        val model = step.params.model
        val target = replayTarget(provider, step.params)
        val projected = target.project(step.messages)
        val request = if (projected === step.messages) step else step.copy(messages = projected)
        val payload = request.measurementPayload(target)
        val media = payload.mediaSnapshot(files)
        val body = payload.bodyBytes(files, model.requestSizeLimitMb > 0)
        val capacity = model.inputCapacity(outputReserve, strictInputTokens)
        val order = if (trackPrefix && provider != null && media.versions != null) mutableListOf<PrefixBlock>() else null
        val costs = payload.messages.inputCosts(payload.schema, order)
        return PreparedModelRequest(
            request,
            RequestBudget(
                inputTokens = costs.total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                inputLimit = capacity.available,
                bodyBytes = body,
                bodyLimit = model.requestBodyLimitBytes,
                capacity = capacity,
                costs = costs,
                prefix = if (order != null && provider != null && media.versions != null) {
                    request.inputPrefix(provider, payload, media.versions, order, costs.toolDefinitions.toInt())
                } else null,
                localMedia = media.local,
                scope = scope,
            ),
            beforeReplay = step,
        )
    }

    override suspend fun prepareCompressionStep(
        messages: List<UIMessage>,
        base: TextGenerationParams,
        provider: ProviderSetting?,
        strictInputTokens: Int?,
    ): PreparedModelRequest {
        val (params, reserve) = base.forToollessCompression(provider)
        return measureStep(
            step = StepRequest(messages, params),
            provider = provider,
            outputReserve = reserve,
            strictInputTokens = strictInputTokens,
            trackPrefix = false,
            scope = MeasurementScope.TOOLLESS_SUMMARY,
        )
    }

    override fun historyTokens(
        renderedHistory: List<UIMessage>,
        provider: ProviderSetting?,
        params: TextGenerationParams?,
    ): Int {
        val target = replayTarget(provider, params)
        return renderedHistory.measurementPayload(target).messages.messageTokens()
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    override suspend fun estimateHistoryBytes(
        renderedHistory: List<UIMessage>,
        provider: ProviderSetting?,
        params: TextGenerationParams?,
        exact: Boolean,
    ): RequestSizeEstimate = renderedHistory.estimateRequestBytes(replayTarget(provider, params), files, exact)

    override suspend fun inspectTrim(
        messages: List<UIMessage>,
        provider: ProviderSetting?,
        params: TextGenerationParams?,
        original: (UIMessage) -> UIMessage,
        includeSmall: Boolean,
        allowFold: (Uuid, Int) -> Boolean,
        include: (Uuid, Int) -> Boolean,
    ): HistoryTrimStats = messages.inspectHistoryTrim(
        replay = provider?.let { replayTarget(it, params) },
        original = original,
        includeSmall = includeSmall,
        allowFold = allowFold,
        include = include,
    )

    override suspend fun listAttachments(
        messages: List<UIMessage>,
        provider: ProviderSetting?,
        include: (Uuid, Int) -> Boolean,
    ): List<AttachmentSize> {
        require(provider == null || this !== RequestMeter.PROVIDERLESS) {
            "Provider-specific attachment sizing requires host file facts"
        }
        return messages.listAttachments(provider, files, include)
    }

    override suspend fun measureSlice(
        slice: List<UIMessage>,
        replay: ReplayTarget,
        precedingUser: ReplayQuestion?,
        partial: Boolean,
        includeBytes: Boolean,
    ): SliceMeasurement? {
        val payload = replay.project(slice, precedingUser).measurementPayload(replay)
        if (payload.messages.isEmpty()) return null
        val tokens = payload.messages.messageTokens() - if (partial) 6L else 0L
        val bytes = if (includeBytes) payload.bodyBytes(files, exact = true) - if (partial) 32L else 0L else 0L
        return SliceMeasurement(tokens, bytes)
    }
}
