package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.UsageRecorder
import me.rerere.rikkahub.data.ai.UsageSource
import me.rerere.rikkahub.data.ai.UsageTag
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.ai.targetFor
import me.rerere.rikkahub.data.ai.routeKey

/** Read the same settings snapshot as the chat model; caching belongs to the turn. */
internal class ImageOcr(
    private val settings: Settings,
    private val providers: ProviderManager,
    private val usage: UsageRecorder,
    private val current: () -> Settings,
) {
    suspend fun read(part: UIMessagePart.Image): String {
        val selectedModel = settings.findModelById(settings.ocrModelId) ?: return "[Image]"
        val target = settings.targetFor(selectedModel) ?: return "[Image]"
        val model = target.model
        val live = current()
        if (live.findModelById(model.id)?.let { live.targetFor(it) }?.routeKey() != target.routeKey()) return "[Image]"
        val providerSetting = target.setting
        val provider = usage.wrap(
            providers.getProviderByType(providerSetting),
            UsageTag(UsageSource.OCR),
        )
        val result = provider.generateText(
            providerSetting = providerSetting,
            messages = listOf(
                UIMessage.system(settings.ocrPrompt),
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Image(part.url))
                )
            ),
            params = TextGenerationParams(
                model = model,
                customHeaders = model.customHeaders,
                customBody = model.customBodies,
            ),
        )
        val content = result.message.toText().ifBlank { error("Empty OCR result") }
        return """
            <image_file_ocr>
               $content
            </image_file_ocr>
            * The image_file_ocr tag contains a description of an image that the user uploaded to you, not the user's prompt.
        """.trimIndent()
    }
}
