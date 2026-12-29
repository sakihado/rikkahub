package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.util.historyFrames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.callTokens
import me.rerere.ai.util.estimateTextTokens
import me.rerere.ai.util.replayPayload

/** Provenance on generated request text only. Never infer a category from a user-supplied string. */
enum class ProjectedText { ATTACHMENT, REFERENCE, SUMMARY, MOVING_NOTE }

private const val CONTEXT_SOURCE = "context_source"

fun UIMessagePart.Text.from(source: ProjectedText) = copy(
    metadata = JsonObject(metadata.orEmpty() + (CONTEXT_SOURCE to JsonPrimitive(source.name))),
)

val UIMessagePart.projectedSource get() = (metadata?.get(CONTEXT_SOURCE) as? JsonPrimitive)?.content

/** Local, mutually exclusive contributions. A provider observation adjusts the total, not their ratios. */
data class InputCosts(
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

fun List<UIMessage>.inputCosts(schema: String): InputCosts {
    val costs = InputCosts(toolDefinitions = estimateText(schema), framing = 128L + historyFrames() * 6L)
    for (message in this) costs.count(message.parts, message.isSynthetic || message.role == MessageRole.SYSTEM)
    return costs
}

fun estimateParts(parts: List<UIMessagePart>): Long = InputCosts().apply { count(parts) }.total

fun List<UIMessage>.messageTokens(): Long = historyFrames() * 6L + sumOf { estimateParts(it.parts) }

// The next provider usage is unavailable before dispatch. Count non-ASCII text separately
// so a Chinese prompt is not treated as four ASCII characters per token.
fun estimateText(text: String): Long = estimateTextTokens(text)
