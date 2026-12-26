package me.rerere.ai.util

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.GoogleCrossChannelThoughtPolicy
import me.rerere.ai.provider.ProviderProtocol
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.requestProtocol
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.ThoughtReplayContext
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

/** Request-local facts from the same adapter as the sender. Never put a target in a stored message or budget. */
class ReplayTarget(
    internal val provider: ProviderSetting?,
    googleOrigin: (ProviderSetting.Google) -> String,
    private val googleServerParts: (UIMessagePart.ServerTool, ThoughtReplayContext) -> List<JsonObject>,
    internal val generationOverrides: (TextGenerationParams) -> JsonObject,
    openRouterDetails: (ProviderSetting.OpenAI) -> Boolean,
) {
    internal val protocol = provider?.requestProtocol()
    internal val thoughts = (provider as? ProviderSetting.Google)?.let {
        ThoughtReplayContext(googleOrigin(it), it.crossChannelThoughtPolicy)
    }
    internal val responses = protocol == ProviderProtocol.OPENAI_RESPONSES
    internal val useReasoningDetails = provider is ProviderSetting.OpenAI &&
        protocol == ProviderProtocol.OPENAI_CHAT_COMPLETIONS &&
        provider.includeHistoryReasoning && openRouterDetails(provider)

    internal fun serverBytes(part: UIMessagePart.ServerTool, message: UIMessage): Long {
        // GenerateContent can remove signatures inside either block. Count only the blocks
        // the adapter would emit, not the parsed input/output or the original metadata.
        if (provider is ProviderSetting.Google && protocol == ProviderProtocol.GOOGLE_GENERATE_CONTENT) {
            return googleServerParts(part, checkNotNull(thoughts).forMessage(message))
                .sumOf { it.toString().toByteArray().size.toLong() }
        }
        return if (part.replayedBy(provider)) part.replayBytes() else 0L
    }
}

/** Protocol adapters discard foreign server items. A discarded block cannot fund a trim. */
internal fun UIMessagePart.ServerTool.replayedBy(provider: ProviderSetting?): Boolean {
    val meta = metadataAs<ServerToolMetadata>()
    val protocol = meta?.protocol
    return when (provider?.requestProtocol()) {
        null -> true
        ProviderProtocol.OPENAI_RESPONSES -> protocol == null || protocol == ServerToolProtocol.OPENAI_RESPONSES
        ProviderProtocol.OPENAI_CHAT_COMPLETIONS -> false
        ProviderProtocol.CLAUDE_MESSAGES -> protocol == null || protocol == ServerToolProtocol.ANTHROPIC_MESSAGES
        ProviderProtocol.GOOGLE_INTERACTIONS ->
            protocol == ServerToolProtocol.GOOGLE_INTERACTIONS && meta.call != null && meta.result != null
        ProviderProtocol.GOOGLE_GENERATE_CONTENT ->
            (protocol == null || protocol == ServerToolProtocol.GOOGLE_GENERATE_CONTENT) &&
                (meta?.call != null || meta?.result != null)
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
    val provider = target.provider as? ProviderSetting.Google ?: return 0L
    if (ignoreGoogleThoughtSignatures || parts.none { !it.metadata.isNullOrEmpty() }) return 0L
    val interactions = target.protocol == ProviderProtocol.GOOGLE_INTERACTIONS
    val replay = checkNotNull(target.thoughts)
    var bytes = 0L
    for (part in parts) {
        if (part.metadata.isNullOrEmpty()) continue
        val signature = if (interactions) {
            if (part !is UIMessagePart.Tool) continue
            part.metadataAs<GoogleInteractionsMetadata>()?.signature
        } else {
            if (part !is UIMessagePart.Tool && part !is UIMessagePart.Text && part !is UIMessagePart.Image) continue
            val meta = part.metadataAs<GoogleThoughtMetadata>() ?: continue
            meta.thoughtSignature?.takeUnless { replay.isForeignOrUnknown(meta.signatureOrigin) }
        }
        if (signature != null) bytes += signature.toByteArray().size
    }
    return bytes
}

/** Measurement only. Never send these copies, persist them, or turn opaque data into chat text. */
fun UIMessage.historyPayloads(target: ReplayTarget, transportOnly: ((Long) -> Unit)? = null): List<UIMessagePart> {
    val provider = target.provider
    if (provider == null || parts.none { it is UIMessagePart.Reasoning || it is UIMessagePart.ServerTool }) return parts
    // Responses only serializes reasoning and server items in assistant content groups.
    if (target.responses && role != MessageRole.ASSISTANT) {
        return parts.filterNot { it is UIMessagePart.Reasoning || it is UIMessagePart.ServerTool }
    }
    val replay = target.thoughts?.forMessage(this)
    fun opaqueBytes(data: String?) {
        if (data != null) transportOnly?.invoke(data.toByteArray().size.toLong())
    }
    var chatThought = false
    val encrypted = mutableMapOf<String, Boolean>()
    fun reasoning(part: UIMessagePart.Reasoning): String? = when {
        target.responses -> {
            val meta = part.metadataAs<OpenAIReasoningMetadata>()
            val opaque = meta?.encryptedContent
            val previous = meta?.reasoningId?.let { encrypted.putIfAbsent(it, opaque != null) }
            val summary = part.reasoningType == ReasoningType.SUMMARY_TEXT
            if (previous == null) opaqueBytes(opaque)
            if (summary || !(previous ?: (opaque != null))) part.reasoning else ""
        }
        provider is ProviderSetting.OpenAI -> if (chatThought || !provider.includeHistoryReasoning) null else {
            chatThought = true
            val details = part.metadataAs<OpenRouterReasoningMetadata>()?.reasoningDetails
            if (!details.isNullOrEmpty() && target.useReasoningDetails) {
                val visible = JsonArray(details.map { item ->
                    if (item !is JsonObject) item else {
                        val fields = item - "signature"
                        JsonObject(if (item["type"] == JsonPrimitive("reasoning.encrypted")) fields - "data" else fields)
                    }
                }).toString()
                transportOnly?.invoke(details.toString().toByteArray().size.toLong() - visible.toByteArray().size)
                visible
            } else part.reasoning
        }
        provider is ProviderSetting.Claude -> {
            val meta = part.metadataAs<ClaudeReasoningMetadata>()
            opaqueBytes(meta?.redactedData ?: meta?.signature)
            if (meta?.redactedData != null) "" else part.reasoning
        }
        provider is ProviderSetting.Google -> if (target.protocol == ProviderProtocol.GOOGLE_INTERACTIONS) {
            if (ignoreGoogleThoughtSignatures) part.reasoning else {
                part.metadataAs<GoogleInteractionsMetadata>()?.signature?.let { opaqueBytes(it); part.reasoning }
            }
        } else {
            val meta = part.metadataAs<GoogleThoughtMetadata>()
            val policy = checkNotNull(replay)
            when {
                !policy.isForeignOrUnknown(meta?.signatureOrigin) -> {
                    opaqueBytes(meta?.thoughtSignature)
                    part.reasoning
                }
                policy.effectivePolicy == GoogleCrossChannelThoughtPolicy.SKIP_FOREIGN_THOUGHT_AND_BYPASS_TOOLS -> null
                else -> part.reasoning
            }
        }
        else -> part.reasoning
    }
    return parts.mapNotNull { part ->
        when (part) {
            is UIMessagePart.Reasoning -> reasoning(part)?.let { part.copy(reasoning = it) }
            is UIMessagePart.ServerTool -> if (provider is ProviderSetting.Google && ignoreGoogleThoughtSignatures) {
                part.output?.let { UIMessagePart.Text("[Previous server tool result: ${part.toolName}]\n$it") }
            } else part.takeIf { it.replayedBy(provider) }
            is UIMessagePart.Tool -> {
                if (part.isExecuted) {
                    chatThought = false
                    encrypted.clear()
                }
                part
            }
            else -> part
        }
    }
}
