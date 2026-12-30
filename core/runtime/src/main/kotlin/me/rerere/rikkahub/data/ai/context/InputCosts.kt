package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.util.historyFrames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolText
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.callEnvelopeTokens
import me.rerere.ai.util.argumentTokens
import me.rerere.ai.util.estimateTextTokens
import me.rerere.ai.util.replayPayload

/** Provenance on generated request text only. Never infer a category from a user-supplied string. */
enum class ProjectedText { ATTACHMENT, REFERENCE, SUMMARY, MOVING_NOTE, PROGRESS_HINT }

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
    var toolEnvelope: Long = 0,
    var references: Long = 0,
    var indexes: Long = 0,
    var summaries: Long = 0,
    var attachments: Long = 0,
    val framing: Long = 0,
    var mediaMargin: Long = 0,
) {
    val total get() = body + promptsAndMemory + toolDefinitions + toolInput + toolOutput + references +
        toolEnvelope + indexes + summaries + attachments + framing + mediaMargin

    fun count(parts: List<UIMessagePart>, prompt: Boolean = false, output: Boolean = false) {
        for (part in parts) count(part, prompt, output)
    }

    internal fun count(part: UIMessagePart, prompt: Boolean, output: Boolean = false) {
        when (part) {
            is UIMessagePart.Text -> {
                val tokens = estimateText(part.text)
                when (val text = part.toolText) {
                    ToolText.Index -> indexes += tokens
                    ToolText.Reference -> references += tokens
                    is ToolText.Evidence -> {
                        // Round the whole emitted text only once. Assign the remainder to its wrapper.
                        val arguments = minOf(tokens, text.arguments)
                        val result = minOf(tokens - arguments, text.result)
                        toolInput += arguments
                        if (text.referenced) references += result else toolOutput += result
                        toolEnvelope += tokens - arguments - result
                    }
                    null -> when (part.projectedSource) {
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
            }
            is UIMessagePart.Reasoning -> body += estimateText(part.reasoning)
            is UIMessagePart.Tool -> {
                toolEnvelope += part.callEnvelopeTokens()
                toolInput += part.argumentTokens()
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

fun List<UIMessage>.inputCosts(schema: String): InputCosts = inputCosts(schema, null)

internal fun List<UIMessage>.inputCosts(schema: String, order: MutableList<PrefixBlock>?): InputCosts {
    val costs = InputCosts(toolDefinitions = estimateText(schema), framing = 128L + historyFrames() * 6L)
    for (message in this) {
        val prompt = message.isSynthetic || message.role == MessageRole.SYSTEM
        for ((index, part) in message.parts.withIndex()) {
            costs.count(part, prompt)
            // The framing allowance is not evidence of cacheable tokens. IDs are not sent;
            // unlike calibration, this comparison includes notes exactly where they appear.
            order?.add(PrefixBlock(part.version(), message.role.takeIf { index == 0 },
                (costs.total - costs.framing).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()))
        }
    }
    return costs
}

fun estimateParts(parts: List<UIMessagePart>): Long = InputCosts().apply { count(parts) }.total

fun List<UIMessage>.messageTokens(): Long = historyFrames() * 6L + sumOf { estimateParts(it.parts) }

// The next provider usage is unavailable before dispatch. Count non-ASCII text separately
// so a Chinese prompt is not treated as four ASCII characters per token.
fun estimateText(text: String): Long = estimateTextTokens(text)
