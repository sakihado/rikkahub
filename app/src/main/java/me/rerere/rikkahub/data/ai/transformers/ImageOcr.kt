package me.rerere.rikkahub.data.ai.transformers

import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.GenerationBinding
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.UsageRecorder
import me.rerere.rikkahub.data.ai.UsageSource
import me.rerere.rikkahub.data.ai.UsageTag

/** Read the same settings snapshot as the chat model; caching belongs to the turn. */
internal class ImageOcr(
    private val selected: LocalExecutionTarget?,
    private val prompt: String,
    private val providers: ProviderManager,
    private val usage: UsageRecorder,
    private val current: () -> LocalExecutionTarget?,
) {
    suspend fun read(part: UIMessagePart.Image): String {
        val target = selected ?: return "[Image]"
        val model = target.model
        fun valid() = current()?.requestKey == target.requestKey
        if (!valid()) return "[Image]"
        val providerSetting = target.setting
        val provider = usage.wrap(
            providers.getProviderByType(providerSetting),
            UsageTag(UsageSource.OCR),
        )
        val result = withContext(GenerationBinding { check(valid()) { "OCR authorization changed" } }) {
            provider.generateText(
                providerSetting = providerSetting,
                messages = listOf(
                    UIMessage.system(prompt),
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
        }
        check(valid()) { "OCR authorization changed" }
        val content = result.message.toText().ifBlank { error("Empty OCR result") }
        return """
            <image_file_ocr>
               $content
            </image_file_ocr>
            * The image_file_ocr tag contains a description of an image that the user uploaded to you, not the user's prompt.
        """.trimIndent()
    }
}
