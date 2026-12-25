package me.rerere.ai.util

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.GoogleCrossChannelThoughtPolicy
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.google.ThoughtReplayContext
import me.rerere.ai.provider.providers.google.thoughtSignatureOrigin
import me.rerere.ai.provider.usesInteractionsApi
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Protocol adapters discard foreign server items. A discarded block cannot fund a trim. */
fun UIMessagePart.ServerTool.replayedBy(provider: ProviderSetting?): Boolean {
    val protocol = metadataAs<ServerToolMetadata>()?.protocol
    return when (provider) {
        null -> true
        is ProviderSetting.Claude -> protocol == null || protocol == ServerToolProtocol.ANTHROPIC_MESSAGES
        is ProviderSetting.OpenAI -> provider.useResponseApi &&
            (protocol == null || protocol == ServerToolProtocol.OPENAI_RESPONSES)
        is ProviderSetting.Google -> if (provider.usesInteractionsApi()) {
            val meta = metadataAs<ServerToolMetadata>()
            protocol == ServerToolProtocol.GOOGLE_INTERACTIONS && meta?.call != null && meta.result != null
        } else {
            val meta = metadataAs<ServerToolMetadata>()
            (protocol == null || protocol == ServerToolProtocol.GOOGLE_GENERATE_CONTENT) &&
                (meta?.call != null || meta?.result != null)
        }
        else -> false
    }
}

fun UIMessagePart.ServerTool.replayPayload(): Pair<String, String> {
    val meta = metadataAs<ServerToolMetadata>()
    val call = meta?.call
    // Responses emits a single raw item, not another copy of its parsed output.
    if (meta?.protocol == ServerToolProtocol.OPENAI_RESPONSES && call != null) return call.toString() to ""
    val sent = if (meta?.protocol == ServerToolProtocol.ANTHROPIC_MESSAGES && call != null && input != null) {
        JsonObject(call + ("input" to input))
    } else call ?: input
    return sent?.toString().orEmpty() to (meta?.result ?: output)?.toString().orEmpty()
}

/** Count transport-only signatures carried outside reasoning and server blocks. Their presence
 * depends on the selected protocol and message, not on the length of the visible tool result. */
internal fun UIMessage.googlePartSignatureBytes(provider: ProviderSetting.Google): Long {
    if (ignoreGoogleThoughtSignatures || parts.none { !it.metadata.isNullOrEmpty() }) return 0L
    val interactions = provider.usesInteractionsApi()
    val replay = ThoughtReplayContext(provider.thoughtSignatureOrigin(), provider.crossChannelThoughtPolicy)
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
fun UIMessage.historyPayloads(provider: ProviderSetting?): List<UIMessagePart> {
    if (provider == null || parts.none { it is UIMessagePart.Reasoning || it is UIMessagePart.ServerTool }) return parts
    val replay = (provider as? ProviderSetting.Google)?.let {
        ThoughtReplayContext(it.thoughtSignatureOrigin(), it.crossChannelThoughtPolicy).forMessage(this)
    }
    var chatThought = false
    val encrypted = mutableMapOf<String, Boolean>()
    fun reasoning(part: UIMessagePart.Reasoning): String? = when (provider) {
        is ProviderSetting.OpenAI -> if (provider.useResponseApi) {
            val meta = part.metadataAs<OpenAIReasoningMetadata>()
            val opaque = meta?.encryptedContent
            val previous = meta?.reasoningId?.let { encrypted.putIfAbsent(it, opaque != null) }
            val summary = part.reasoningType == ReasoningType.SUMMARY_TEXT
            val text = if (summary || !(previous ?: (opaque != null))) part.reasoning else ""
            if (previous == null && opaque != null) opaque + text else text
        } else if (chatThought || !provider.includeHistoryReasoning) null else {
            chatThought = true
            val details = part.metadataAs<OpenRouterReasoningMetadata>()?.reasoningDetails
            if (!details.isNullOrEmpty() && provider.baseUrl.toHttpUrlOrNull()?.host == "openrouter.ai") {
                details.toString()
            } else part.reasoning
        }
        is ProviderSetting.Claude -> {
            val meta = part.metadataAs<ClaudeReasoningMetadata>()
            meta?.redactedData ?: (part.reasoning + meta?.signature.orEmpty())
        }
        is ProviderSetting.Google -> if (provider.usesInteractionsApi()) {
            if (ignoreGoogleThoughtSignatures) part.reasoning else {
                part.metadataAs<GoogleInteractionsMetadata>()?.signature?.let { it + part.reasoning }
            }
        } else {
            val meta = part.metadataAs<GoogleThoughtMetadata>()
            val policy = checkNotNull(replay)
            when {
                !policy.isForeignOrUnknown(meta?.signatureOrigin) -> part.reasoning + meta?.thoughtSignature.orEmpty()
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
