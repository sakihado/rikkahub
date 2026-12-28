package me.rerere.rikkahub.data.model

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.time.Instant

/** Transitional display only. A card reconstructed from history can never resume a local operation.
 * User supplements stay separate: do not quote them as model text or move them to the question. */
internal fun HistoryCandidate.displayMessage(): UIMessage {
    val created = (originals.firstOrNull()?.at ?: Instant.fromEpochMilliseconds(0))
        .toLocalDateTime(TimeZone.currentSystemDefault())
    if (!isAnswer) return UIMessage(id, MessageRole.USER, (originals.single() as HistoryInput).parts, createdAt = created)

    val steps = originals.filterIsInstance<ModelStep>().associateBy { it.id }
    val parts = mutableListOf<UIMessagePart>()
    val segments = mutableListOf<ExecutionSegment>()
    var last: ModelResponse? = null
    var outputStart = 0
    for (item in originals) {
        when (item) {
            is HistoryInput -> if (item.origin == InputOrigin.Runtime) parts.addAll(item.parts)
            is ModelResponse -> {
                last = item
                outputStart = parts.size
                for (block in item.blocks) parts += when (block) {
                    is ResponseBlock.Content -> block.part
                    is ResponseBlock.Call -> UIMessagePart.Tool(
                        toolCallId = block.protocolId,
                        toolName = block.name,
                        input = block.arguments,
                        metadata = block.metadata,
                        output = calls.getValue(block.id).result?.output.orEmpty(),
                        approvalState = calls.getValue(block.id).approval,
                        interactionId = block.id.toString(),
                        retired = true,
                    )
                }
                if (parts.size > outputStart) {
                    segments += ExecutionSegment(outputStart, parts.size, steps.getValue(item.stepId).source, userAnchor = questionId)
                }
            }
            else -> Unit
        }
    }
    return UIMessage(
        id, MessageRole.ASSISTANT, parts, createdAt = created, executionSegments = segments,
        stepCount = steps.size, outputStart = outputStart, lastUsage = last?.usage,
        emptyRequestSource = last?.takeIf { it.blocks.isEmpty() }?.let { steps.getValue(it.stepId).source },
    )
}
