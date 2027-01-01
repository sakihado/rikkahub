package me.rerere.ai.util

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.GoogleCompatibility
import me.rerere.ai.provider.ProviderProtocol
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.requestProtocol
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ThoughtReplayContext
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.GoogleInteractionsMetadata
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.OpenRouterReasoningMetadata
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.projectParts

/** Request-local facts from the same adapter as the sender. Never put a target in a stored message or budget. */
class ReplayTarget(
    internal val provider: ProviderSetting?,
    params: TextGenerationParams?,
    googleOrigin: (ProviderSetting.Google) -> String,
    internal val generationOverrides: (TextGenerationParams) -> JsonObject,
    internal val nativeServer: (UIMessagePart.ServerTool, ProviderProtocol?, String?) -> Boolean,
    internal val chatReasoningIndices: (List<UIMessagePart>) -> Set<Int>,
    private val googleToolFields: ((GoogleCompatibility, TextGenerationParams) -> JsonObject)? = null,
    openRouterDetails: (ProviderSetting.OpenAI) -> Boolean,
) {
    private val google = (provider as? ProviderSetting.Google)?.compatibility
    internal val protocol = google?.protocol ?: provider?.requestProtocol()
    internal val thoughts = (provider as? ProviderSetting.Google)?.let {
        ThoughtReplayContext(googleOrigin(it), it.crossChannelThoughtPolicy)
    }
    internal val responses = protocol == ProviderProtocol.OPENAI_RESPONSES
    private val chatThoughts = provider is ProviderSetting.OpenAI &&
        protocol == ProviderProtocol.OPENAI_CHAT_COMPLETIONS && provider.includeHistoryReasoning
    internal val useReasoningDetails = chatThoughts && openRouterDetails(provider as ProviderSetting.OpenAI)
    internal val key = ReplayKey(
        params?.let { provider?.executionSource(it.model, it.customHeaders) },
        params?.model?.supportsFunctions != false,
        params == null || Modality.IMAGE in params.model.inputModalities,
        chatThoughts, useReasoningDetails,
        google?.allowsNativeServerHistory != false, thoughts,
    )
    internal val thoughtKeys = when (protocol) {
        ProviderProtocol.OPENAI_RESPONSES -> setOf("reasoning_id", "encrypted_content")
        ProviderProtocol.OPENAI_CHAT_COMPLETIONS -> setOf("openrouter_reasoning_details")
        ProviderProtocol.CLAUDE_MESSAGES -> setOf("signature", "claude_redacted_data")
        ProviderProtocol.GOOGLE_INTERACTIONS -> setOf("interactions_signature")
        ProviderProtocol.GOOGLE_GENERATE_CONTENT -> setOf("thoughtSignature", "signature_origin", "is_thought", "google_signature_only")
        null -> emptySet()
    }

    /** Only full requests pay for tool declarations; never price a Google request as generic tools. */
    internal fun toolDeclarations(params: TextGenerationParams): JsonObject? = google?.let {
        val encode = requireNotNull(googleToolFields) { "Google measurement requires the protocol adapter" }
        encode(it, params)
    }
}

/** Only strip opaque fields on known protocol envelopes, never inside user/tool arguments. */
private fun JsonObject.tokenView(protocol: ServerToolProtocol?): JsonObject {
    val fields = when (protocol) {
        ServerToolProtocol.GOOGLE_GENERATE_CONTENT -> this - "thoughtSignature"
        ServerToolProtocol.GOOGLE_INTERACTIONS -> this - "signature"
        ServerToolProtocol.OPENAI_RESPONSES, ServerToolProtocol.ANTHROPIC_MESSAGES -> this - "encrypted_content"
        null -> return this
    }
    val content = fields["content"] as? JsonArray
    if (protocol == ServerToolProtocol.ANTHROPIC_MESSAGES && content != null) {
        return JsonObject(fields + ("content" to JsonArray(content.map {
            if (it is JsonObject && "encrypted_content" in it) JsonObject(it - "encrypted_content") else it
        })))
    }
    return JsonObject(fields)
}

fun UIMessagePart.ServerTool.replayPayload(tokensOnly: Boolean = false): Pair<String, String> {
    val meta = metadataAs<ServerToolMetadata>()
    fun render(block: JsonObject) = (if (tokensOnly) block.tokenView(meta?.protocol) else block).toString()
    val call = meta?.call
    val input = this.input
    // Responses emits a single raw item, not another copy of its parsed output.
    if (meta?.protocol == ServerToolProtocol.OPENAI_RESPONSES) {
        return if (call != null) render(call) to "" else input?.toString().orEmpty() to output?.toString().orEmpty()
    }
    val sent = if (meta?.protocol == ServerToolProtocol.ANTHROPIC_MESSAGES && call != null && input != null) {
        JsonObject(call + ("input" to input))
    } else call
    val request = sent?.let(::render) ?: input?.toString().orEmpty()
    return request to (meta?.result?.let(::render) ?: output?.toString().orEmpty())
}

internal fun UIMessagePart.ServerTool.replayBytes(): Long {
    val (call, result) = replayPayload()
    return call.toByteArray().size.toLong() + result.toByteArray().size
}

/** Count transport-only signatures carried outside reasoning and server blocks. Their presence
 * depends on the selected protocol and message, not on the length of the visible tool result. */
internal fun UIMessage.googlePartSignatureBytes(target: ReplayTarget): Long {
    if (target.provider !is ProviderSetting.Google) return 0L
    val interactions = target.protocol == ProviderProtocol.GOOGLE_INTERACTIONS
    val replay = checkNotNull(target.thoughts).forMessage(this)
    var bytes = 0L
    var previous: UIMessagePart.Tool? = null
    var through = -1
    for ((index, part) in parts.withIndex()) {
        val signature = when {
            interactions -> if (part is UIMessagePart.Tool && !replay.ignoreSignatures)
                part.metadataAs<GoogleInteractionsMetadata>()?.signature else null
            part is UIMessagePart.Tool -> {
                val first = previous == null || previous.stepIndex != part.stepIndex || index > through + 1
                previous = part
                through = index + part.followingPartCount
                replay.callSignature(part, first)
            }
            part is UIMessagePart.Text || part is UIMessagePart.Image -> {
                val meta = part.metadataAs<GoogleThoughtMetadata>() ?: continue
                meta.thoughtSignature?.takeUnless { replay.isForeignOrUnknown(meta.signatureOrigin) }
            }
            else -> null
        }
        if (signature != null) bytes += signature.toByteArray().size
    }
    return bytes
}

/** Measurement only. Never send these copies, persist them, or turn opaque data into chat text. */
internal fun UIMessage.countedHistory(target: ReplayTarget, transportOnly: (Long) -> Unit): UIMessage {
    val provider = target.provider ?: return this
    if (parts.none { it is UIMessagePart.Reasoning }) return this
    fun opaqueBytes(data: String?) {
        if (data != null) transportOnly(data.toByteArray().size.toLong())
    }
    val selected = if (target.protocol == ProviderProtocol.OPENAI_CHAT_COMPLETIONS)
        target.chatReasoningIndices(parts) else null
    val encrypted = mutableMapOf<String, Boolean>()
    fun reasoning(index: Int, part: UIMessagePart.Reasoning): String? = when {
        target.responses -> {
            val meta = part.metadataAs<OpenAIReasoningMetadata>()
            val opaque = meta?.encryptedContent
            val previous = meta?.reasoningId?.let { encrypted.putIfAbsent(it, opaque != null) }
            val summary = part.reasoningType == ReasoningType.SUMMARY_TEXT
            if (previous == null) opaqueBytes(opaque)
            if (summary || !(previous ?: (opaque != null))) part.reasoning else ""
        }
        selected != null -> if (index !in selected) null else {
            val details = part.metadataAs<OpenRouterReasoningMetadata>()?.reasoningDetails
            if (!details.isNullOrEmpty() && target.useReasoningDetails) {
                val visible = JsonArray(details.map { item ->
                    if (item !is JsonObject) item else {
                        val fields = item - "signature"
                        JsonObject(if (item["type"] == JsonPrimitive("reasoning.encrypted")) fields - "data" else fields)
                    }
                }).toString()
                transportOnly(details.toString().toByteArray().size.toLong() - visible.toByteArray().size)
                visible
            } else part.reasoning
        }
        provider is ProviderSetting.Claude -> {
            val meta = part.metadataAs<ClaudeReasoningMetadata>()
            opaqueBytes(meta?.redactedData ?: meta?.signature)
            if (meta?.redactedData != null) "" else part.reasoning
        }
        provider is ProviderSetting.Google -> {
            if (!ignoreGoogleThoughtSignatures) {
                val signature = if (target.protocol == ProviderProtocol.GOOGLE_INTERACTIONS)
                    part.metadataAs<GoogleInteractionsMetadata>()?.signature else part.metadataAs<GoogleThoughtMetadata>()?.thoughtSignature
                opaqueBytes(signature)
            }
            part.reasoning
        }
        else -> part.reasoning
    }
    return mapRequestParts { index, part ->
        when (part) {
            is UIMessagePart.Reasoning -> reasoning(index, part)?.let { if (it == part.reasoning) part else part.copy(reasoning = it) }
            is UIMessagePart.Tool -> {
                encrypted.clear()
                part
            }
            else -> part
        }
    }
}

/** One-to-one replacements or omissions. Keep the common, unchanged case allocation free. */
internal inline fun UIMessage.mapRequestParts(transform: (Int, UIMessagePart) -> UIMessagePart?): UIMessage {
    var out: MutableList<UIMessagePart>? = null
    var indices: MutableList<Int>? = null
    for ((i, part) in parts.withIndex()) {
        val next = transform(i, part)
        if (next !== part && out == null) {
            out = parts.subList(0, i).toMutableList()
            indices = MutableList(i) { it }
        }
        if (next != null) {
            out?.add(next)
            indices?.add(i)
        }
    }
    val result = out ?: return this
    return if (result.size == parts.size) copy(parts = result) else projectParts(result, checkNotNull(indices)::get)
}
