package me.rerere.ai.util

import androidx.core.net.toUri
import me.rerere.ai.provider.GoogleCompatibility
import me.rerere.ai.provider.ProviderProtocol
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.google.isInteractionsServerToolCall
import me.rerere.ai.provider.providers.google.isInteractionsServerToolResult
import me.rerere.ai.provider.providers.google.thoughtSignatureOrigin
import me.rerere.ai.provider.providers.google.toolFields
import me.rerere.ai.provider.providers.openai.ReasoningReplayFormat
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.isClaudeServerToolResultType
import me.rerere.ai.provider.providers.claude.isClaudeServerToolUseType
import me.rerere.ai.provider.providers.openai.chatReasoningIndices
import me.rerere.ai.provider.providers.openai.isOpenAIServerToolCall
import me.rerere.ai.provider.providers.openai.reasoningReplayFormat
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.net.URI
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal fun ProviderSetting.requestHistory(messages: List<UIMessage>, params: TextGenerationParams) =
    replayTarget(params).project(messages)

fun ProviderSetting?.replayTarget(params: TextGenerationParams? = null) = ReplayTarget(
    this, params, ProviderSetting.Google::thoughtSignatureOrigin,
    generationOverrides = this::generationOverrides,
    googleToolFields = GoogleCompatibility::toolFields,
    nativeServer = ::nativeServer,
    chatReasoningIndices = ::chatReasoningIndices,
) {
    reasoningReplayFormat(it.baseUrl.toHttpUrlOrNull()?.host) == ReasoningReplayFormat.OPENROUTER_DETAILS
}

/** Match original item kinds and association, never reconstruct a server tool from
 * its display name or trust a generic call-shaped payload on a different endpoint. */
private fun nativeServer(tool: UIMessagePart.ServerTool, protocol: ProviderProtocol?, googleOrigin: String?): Boolean {
    if (!tool.isFinished) return false
    val meta = tool.metadataAs<ServerToolMetadata>() ?: return false
    val call = meta.call ?: return false
    val result = meta.result
    fun JsonObject.field(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    val kind = call.field("type").orEmpty()
    return when (protocol) {
        ProviderProtocol.OPENAI_RESPONSES -> meta.protocol == ServerToolProtocol.OPENAI_RESPONSES &&
            isOpenAIServerToolCall(kind) && call.field("id") == tool.toolCallId
        ProviderProtocol.CLAUDE_MESSAGES -> meta.protocol == ServerToolProtocol.ANTHROPIC_MESSAGES &&
            kind.isClaudeServerToolUseType() && result != null && result.field("type").isClaudeServerToolResultType() &&
            call.field("id") == tool.toolCallId && result.field("tool_use_id") == tool.toolCallId
        ProviderProtocol.GOOGLE_INTERACTIONS -> meta.protocol == ServerToolProtocol.GOOGLE_INTERACTIONS &&
            isInteractionsServerToolCall(kind) && result != null && isInteractionsServerToolResult(result.field("type").orEmpty()) &&
            call.field("id") == tool.toolCallId && result.field("call_id") == tool.toolCallId
        ProviderProtocol.GOOGLE_GENERATE_CONTENT -> {
            val request = call["toolCall"] as? JsonObject ?: return false
            val response = result?.get("toolResponse") as? JsonObject ?: return false
            meta.protocol == ServerToolProtocol.GOOGLE_GENERATE_CONTENT && meta.signatureOrigin == googleOrigin &&
                tool.toolCallId.isNotBlank() && request.field("id") == tool.toolCallId && response.field("id") == tool.toolCallId &&
                request.field("toolType")?.let { it == tool.toolName } != false &&
                response.field("toolType")?.let { it == tool.toolName } != false
        }
        else -> false
    }
}

/** Exact sizing warms the same image cache used by FileEncoder at dispatch. */
object AndroidRequestFiles : RequestFiles {
    private fun file(url: String): File? =
        runCatching { url.toUri().path }.getOrNull()?.let(::File)
            ?: runCatching { File(URI(url)) }.getOrNull()

    override fun length(url: String): Long = file(url)?.takeIf { it.exists() }?.length() ?: 0L

    override fun imageBase64Bytes(url: String, exact: Boolean, passthroughLossless: Boolean): Long? {
        val source = file(url) ?: return null
        val mime = source.guessImageMimeTypeOrNull() ?: "image/jpeg"
        return estimateImageBase64Bytes(source, mime, exact, passthroughLossless)
    }

    override fun isRegularFile(url: String): Boolean? =
        runCatching { File(URI(url)).isFile }.getOrNull()

    override fun mediaRevision(url: String): String? {
        if (!url.startsWith("file:")) return null
        return (runCatching { File(URI(url)) }.getOrNull()
            ?: runCatching { url.toUri().path }.getOrNull()?.let(::File))?.mediaRevision()
    }
}

// Read metadata, not pages. A replacement at the same URI must invalidate both caches.
fun File.mediaRevision(): String? = runCatching {
    val attrs = java.nio.file.Files.readAttributes(toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
    if (!attrs.isRegularFile) return null
    val identity = attrs.fileKey() ?: return null
    "$identity:${attrs.size()}:${attrs.lastModifiedTime()}:${attrs.creationTime()}"
}.getOrNull()
