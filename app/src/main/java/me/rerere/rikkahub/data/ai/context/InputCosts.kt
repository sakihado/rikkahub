package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isVisualBookPdfPart
import me.rerere.ai.util.callTokens
import me.rerere.ai.util.historyPayloads
import me.rerere.ai.util.replayPayload

/** Provenance on generated request text only. Never infer a category from a user-supplied string. */
internal enum class ProjectedText { ATTACHMENT, REFERENCE, SUMMARY, MOVING_NOTE }

private const val CONTEXT_SOURCE = "context_source"

internal fun UIMessagePart.Text.from(source: ProjectedText) = copy(
    metadata = JsonObject(metadata.orEmpty() + (CONTEXT_SOURCE to JsonPrimitive(source.name))),
)

internal val UIMessagePart.projectedSource get() = (metadata?.get(CONTEXT_SOURCE) as? JsonPrimitive)?.content

// A parsed Document remains beside its extracted text for the provider adapter. Only native PDFs
// and visual books add another payload. Use the same view for transport and token estimates.
internal fun List<UIMessage>.payloads(
    provider: ProviderSetting?,
    pdf: ProviderCapabilities.Pdf,
    transportOnly: ((Long) -> Unit)? = null,
): List<UIMessage> {
    fun payload(part: UIMessagePart): UIMessagePart? = when (part) {
        is UIMessagePart.Document -> part.takeIf {
            it.isVisualBookPdfPart() || pdf != ProviderCapabilities.Pdf.TEXT &&
                (it.mime.equals("application/pdf", true) || it.fileName.endsWith(".pdf", true))
        }
        is UIMessagePart.Tool -> if (part.output.any { it is UIMessagePart.Document || it is UIMessagePart.Reasoning }) {
            part.copy(output = part.output.mapNotNull(::payload))
        } else part
        else -> part
    }
    return map { message ->
        val parts = message.historyPayloads(provider, transportOnly).mapNotNull(::payload)
        if (parts == message.parts) message else message.copy(parts = parts)
    }
}

/** Local, mutually exclusive contributions. A provider observation adjusts the total, not their ratios. */
internal data class InputCosts(
    var body: Long = 0,
    var promptsAndMemory: Long = 0,
    val toolDefinitions: Long = 0,
    var toolInput: Long = 0,
    var toolOutput: Long = 0,
    var references: Long = 0,
    var summaries: Long = 0,
    var attachments: Long = 0,
    val framing: Long = 0,
    var mediaMargin: Long = 0,
) {
    val total get() = body + promptsAndMemory + toolDefinitions + toolInput + toolOutput + references +
        summaries + attachments + framing + mediaMargin

    fun count(parts: List<UIMessagePart>, prompt: Boolean = false, output: Boolean = false) {
        for (part in parts) when (part) {
            is UIMessagePart.Text -> {
                val tokens = estimateText(part.text)
                when (part.projectedSource) {
                    ProjectedText.ATTACHMENT.name -> attachments += tokens
                    ProjectedText.REFERENCE.name -> references += tokens
                    ProjectedText.SUMMARY.name -> summaries += tokens
                    else -> when {
                        output -> toolOutput += tokens
                        prompt -> promptsAndMemory += tokens
                        else -> body += tokens
                    }
                }
            }
            is UIMessagePart.Reasoning -> body += estimateText(part.reasoning)
            is UIMessagePart.Tool -> {
                toolInput += part.callTokens()
                count(part.output, output = true)
            }
            is UIMessagePart.ServerTool -> {
                val (call, result) = part.replayPayload(tokensOnly = true)
                toolInput += estimateText(call)
                toolOutput += estimateText(result)
            }
            is UIMessagePart.Image, is UIMessagePart.Audio, is UIMessagePart.Video, is UIMessagePart.Document -> {
                // No tokenizer or page count here. A file URI can be cheap to transmit but expensive to read.
                attachments += 1024
                mediaMargin += if (part is UIMessagePart.Image) 512 else 3072
            }
            else -> Unit
        }
    }
}

internal fun List<UIMessage>.inputCosts(schema: String): InputCosts {
    val costs = InputCosts(toolDefinitions = estimateText(schema), framing = 128L + size * 6L)
    for (message in this) costs.count(message.parts, message.isSynthetic || message.role == MessageRole.SYSTEM)
    return costs
}

internal fun estimateParts(parts: List<UIMessagePart>): Long = InputCosts().apply { count(parts) }.total
