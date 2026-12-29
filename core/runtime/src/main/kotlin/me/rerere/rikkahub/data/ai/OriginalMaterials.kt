package me.rerere.rikkahub.data.ai

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.OriginalSite
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.*
import kotlin.time.Instant

private fun Instant.local() = toLocalDateTime(TimeZone.currentSystemDefault())

internal fun HistoryInput.material(candidate: HistoryCandidate, step: ModelStep? = null) = UIMessage(
    id, MessageRole.USER, parts, createdAt = at.local(),
    originalSite = OriginalSite(candidate.id, candidate.questionId, step?.id, personal = origin == InputOrigin.User),
)

/** One immutable record per row, not a slice of HistoryDisplay. The active prefix, approval
 * receipts, recall and wire replay all address the same rows. No pending inbox or preview here. */
fun List<MessageNode>.contextMaterials(): List<UIMessage> = buildList {
    val selected = hashSetOf<kotlin.uuid.Uuid>()
    for (node in this@contextMaterials) {
        val candidate = node.selectedCandidate
        if (candidate == null) add(node.currentMessage)
        else {
            if (!candidate.isAnswer) selected += candidate.id
            addAll(candidate.materials(candidate.questionId in selected))
        }
    }
    if (selected.isNotEmpty()) require(mapTo(hashSetOf()) { it.id }.size == size) { "Ambiguous history original" }
}

fun HistoryCandidate.materials(questionSelected: Boolean = true): List<UIMessage> {
    if (!isAnswer) return listOf((originals.single() as HistoryInput).material(this))
    val steps = originals.filterIsInstance<ModelStep>().associateBy { it.id }
    val inputs = originals.filterIsInstance<HistoryInput>().associateBy { it.id }
    val last = originals.lastOrNull { it is ModelResponse }
    var anchor = questionId
    var number = 0
    val end = settlement
    val site = OriginalSite(id, questionId)
    val reason = end?.reason ?: AssistantStopReason.RUNNING
    return buildList {
        for (fact in originals) when (fact) {
            is HistoryInput -> if (fact.origin == InputOrigin.Runtime) add(fact.material(this@materials))
            is ModelResponse -> {
                val step = steps.getValue(fact.stepId)
                // Only adoption makes a step's own supplements effective, in their original order.
                for (input in step.supplements) {
                    if (questionSelected) add(inputs.getValue(input).material(this@materials, step))
                    anchor = input
                }
                number++
                val joins = mutableMapOf<Int, String>()
                val parts = fact.blocks.mapIndexed { index, block -> when (block) {
                    is ResponseBlock.Content -> block.part
                    is ResponseBlock.External -> block.part.copy(retired = true,
                        owner = if (block.part.isLocallyOwned) ToolExecutionOwner.UNKNOWN else block.part.owner)
                    is ResponseBlock.Call -> {
                        val call = calls.getValue(block.id)
                        joins[index] = "${block.id}:${call.decision?.id}:${call.result?.id}:${call.result?.outcome}"
                        val tail = (index + 1 until fact.blocks.size).takeWhile { fact.blocks[it] !is ResponseBlock.Call }.size
                        call.tool(number, tail).copy(retired = call.retired || call.result == null)
                    }
                } }
                add(UIMessage(
                    fact.id, MessageRole.ASSISTANT, parts, fact.annotations, createdAt = fact.at.local(),
                    originalSite = site.copy(stepId = step.id, receipts = joins),
                    stepCount = number, committedPartCount = parts.size,
                    stopReason = if (fact === last) reason else AssistantStopReason.COMPLETED,
                    executionSegments = if (parts.isEmpty()) emptyList() else listOf(
                        ExecutionSegment(0, parts.size, step.source,
                            userAnchor = if (fact.withoutInput) null else fact.replayInput ?: anchor,
                            noUserAnchor = fact.withoutInput, intact = questionSelected),
                    ),
                    emptyRequestSource = step.source.takeIf { parts.isEmpty() },
                    usage = fact.usage, lastUsage = fact.lastUsage, estimatedInput = fact.estimatedInput,
                    newInputMedia = fact.newInputMedia, windowKey = fact.windowKey,
                ))
            }
            else -> Unit
        }
        end?.interruptedText?.let { text ->
            add(UIMessage(end.id, MessageRole.ASSISTANT, listOf(UIMessagePart.Text(text)),
                createdAt = end.at.local(), originalSite = site, committedPartCount = 0, stopReason = reason))
        }
        // Preserve the branch cursor before the first response, never invent a model message.
        if (isEmpty()) add(UIMessage(id, MessageRole.ASSISTANT, emptyList(), originalSite = site,
            createdAt = (originals.firstOrNull()?.at ?: Instant.fromEpochMilliseconds(0)).local(),
            committedPartCount = 0, stopReason = reason))
    }
}
