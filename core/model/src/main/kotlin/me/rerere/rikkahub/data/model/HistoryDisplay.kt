package me.rerere.rikkahub.data.model

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.sum
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.time.Instant

/** Only the executor's join on an actual local declaration can produce a live plan. */
fun HistoryCall.tool(step: Int, following: Int = 0): UIMessagePart.Tool {
    val stamp = declaration.delegation
    val runId = dispatch?.delegateRun
    return UIMessagePart.Tool(
        toolCallId = declaration.protocolId, toolName = declaration.name, input = declaration.arguments,
        metadata = declaration.metadata, interactionId = declaration.id.toString(), approvalState = approval,
        executionScope = declaration.executionScope, materialSource = declaration.materialSource,
        delegation = if (stamp == null || runId == null) stamp else stamp.copy(starts = stamp.starts + 1, runId = runId),
        stepIndex = step, followingPartCount = following, retired = retired || unknown,
        startedAt = dispatch?.at, finishedAt = result?.at, outcomeUnknown = unknown,
        // The v1 wire facade expects nonempty output. The original remains a successful empty receipt.
        output = result?.output?.ifEmpty { listOf(UIMessagePart.Text("(no output)")) }.orEmpty(),
    )
}

/** Transitional, non-executable display. Never use the card as a source of a checkpoint or a plan. */
internal fun HistoryCandidate.displayMessage(): UIMessage {
    val created = (originals.firstOrNull()?.at ?: Instant.fromEpochMilliseconds(0))
        .toLocalDateTime(TimeZone.currentSystemDefault())
    if (!isAnswer) return UIMessage(id, MessageRole.USER, (originals.single() as HistoryInput).parts, createdAt = created)
    val steps = originals.filterIsInstance<ModelStep>().associateBy { it.id }
    val parts = mutableListOf<UIMessagePart>()
    val segments = mutableListOf<ExecutionSegment>()
    var last: ModelResponse? = null
    var outputStart = 0
    var responses = 0
    var usage: TokenUsage? = null
    for (item in originals) {
        when (item) {
            is HistoryInput -> if (item.origin == InputOrigin.Runtime) parts.addAll(item.parts)
            is ModelResponse -> {
                last = item
                outputStart = parts.size
                responses++
                usage = usage.sum(item.usage)?.let {
                    if (item.usage == null || (usage == null && responses > 1)) it.copy(partial = true, details = null) else it
                }
                for ((index, block) in item.blocks.withIndex()) parts += when (block) {
                    is ResponseBlock.Content -> block.part
                    is ResponseBlock.External -> block.part.copy(retired = true)
                    is ResponseBlock.Call -> {
                        val after = item.blocks.asSequence().drop(index + 1).takeWhile { it !is ResponseBlock.Call }.count()
                        val call = calls.getValue(block.id)
                        call.tool(responses, after).copy(retired = call.result == null || call.retired)
                    }
                }
                if (parts.size > outputStart) {
                    segments += ExecutionSegment(outputStart, parts.size, steps.getValue(item.stepId).source, userAnchor = questionId)
                }
            }
            else -> Unit
        }
    }
    val count = parts.size
    val end = settlement
    end?.interruptedText?.let { parts += UIMessagePart.Text(it) }
    return UIMessage(
        id, MessageRole.ASSISTANT, parts, createdAt = created, executionSegments = segments,
        stepCount = responses, outputStart = outputStart, lastUsage = last?.lastUsage, usage = usage,
        committedPartCount = count, stopReason = end?.reason ?: AssistantStopReason.RUNNING,
        windowKey = last?.windowKey, estimatedInput = last?.estimatedInput, newInputMedia = last?.newInputMedia == true,
        emptyRequestSource = last?.takeIf { it.blocks.isEmpty() }?.let { steps.getValue(it.stepId).source },
    )
}
