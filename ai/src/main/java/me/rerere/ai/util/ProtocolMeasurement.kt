package me.rerere.ai.util

import androidx.core.net.toUri
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.google.thoughtSignatureOrigin
import me.rerere.ai.provider.providers.google.toGoogleServerToolParts
import me.rerere.ai.provider.providers.openai.ReasoningReplayFormat
import me.rerere.ai.provider.providers.openai.reasoningReplayFormat
import me.rerere.ai.ui.UIMessagePart
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File

fun ProviderSetting?.replayTarget() = ReplayTarget(
    this, ProviderSetting.Google::thoughtSignatureOrigin, UIMessagePart.ServerTool::toGoogleServerToolParts,
    generationOverrides = this::generationOverrides,
) {
    reasoningReplayFormat(it.baseUrl.toHttpUrlOrNull()?.host) == ReasoningReplayFormat.OPENROUTER_DETAILS
}

/** Exact sizing warms the same image cache used by FileEncoder at dispatch. */
object AndroidRequestFiles : RequestFiles {
    private fun file(url: String) = url.toUri().path?.let(::File)

    override fun length(url: String): Long = file(url)?.takeIf { it.exists() }?.length() ?: 0L

    override fun imageBase64Bytes(url: String, exact: Boolean, passthroughLossless: Boolean): Long? {
        val source = file(url) ?: return null
        val mime = source.guessImageMimeTypeOrNull() ?: "image/jpeg"
        return estimateImageBase64Bytes(source, mime, exact, passthroughLossless)
    }
}
