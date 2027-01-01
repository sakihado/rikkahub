package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.ReplayQuestion
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.OriginalSite
import me.rerere.ai.ui.UserOrigin
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.time.Instant

private fun Instant.local() = toLocalDateTime(TimeZone.currentSystemDefault())

fun HistoryInput.material(candidate: HistoryCandidate, step: ModelStep? = null) = UIMessage(
    id, MessageRole.USER, parts, createdAt = at.local(),
    originalSite = OriginalSite(candidate.id, candidate.questionId, step?.id, origin = when (origin) {
        InputOrigin.User -> UserOrigin.USER
        is InputOrigin.Delegated -> UserOrigin.DELEGATED
        InputOrigin.Runtime -> UserOrigin.RUNTIME
        is InputOrigin.Assignment -> UserOrigin.ASSIGNMENT
        is InputOrigin.Report -> UserOrigin.REPORT
    }),
)

fun HistoryCandidate.originalRows(questionSelected: Boolean = true): List<UIMessage> {
    imported?.let { return listOf(it.row()) }
    authored?.let { entry ->
        val origin = UserOrigin.AUTHORED.takeIf { entry.role == MessageRole.USER }
        return listOf(UIMessage(id, entry.role, entry.parts, createdAt = entry.at.local(),
            originalSite = OriginalSite(id, questionId, origin = origin)))
    }
    if (originals.firstOrNull() is RemoteObservation) {
        return listOf(remoteTranscript().copy(translation = null, originalSite = OriginalSite(id, questionId)))
    }
    if (!isAnswer) return listOf((originals.single() as HistoryInput).material(this))
    val steps = originals.filterIsInstance<ModelStep>().associateBy { it.id }
    val inputs = originals.filterIsInstance<HistoryInput>().associateBy { it.id }
    val last = originals.lastOrNull { it is ModelResponse }
    var question = questionId?.let { ReplayQuestion(it) }
    var number = 0
    val end = settlement
    val site = OriginalSite(id, questionId)
    val reason = end?.reason ?: AssistantStopReason.RUNNING
    return buildList {
        for (fact in originals) when (fact) {
            is HistoryInput -> if (fact.origin == InputOrigin.Runtime) add(fact.material(this@originalRows))
            is ModelResponse -> {
                val step = steps.getValue(fact.stepId)
                // Only adoption makes a step's own supplements effective, in their original order.
                for (input in step.supplements) {
                    if (questionSelected) add(inputs.getValue(input).material(this@originalRows, step))
                    question = ReplayQuestion.input(input, question)
                }
                number++
                val joins = mutableMapOf<Int, String>()
                val successful = mutableSetOf<Int>()
                val parts = fact.blocks.mapIndexed { index, block -> when (block) {
                    is ResponseBlock.Content -> block.part
                    is ResponseBlock.External -> block.part.copy(retired = true,
                        owner = if (block.part.isLocallyOwned) ToolExecutionOwner.UNKNOWN else block.part.owner)
                    is ResponseBlock.Call -> {
                        val call = calls.getValue(block.id)
                        if (call.result?.outcome == LocalResult.Outcome.SUCCESS) successful += index
                        joins[index] = "${block.id}:${call.decision?.id}:${call.result?.id}:${call.result?.outcome}"
                        if (call.review != null) joins[index] = "${joins[index]}:${call.review.id}:${call.receipt?.id}"
                        val tail = (index + 1 until fact.blocks.size).takeWhile { fact.blocks[it] !is ResponseBlock.Call }.size
                        call.tool(number, tail).copy(retired = call.retired || call.result == null)
                    }
                } }
                add(UIMessage(
                    fact.id, MessageRole.ASSISTANT, parts, fact.annotations, createdAt = fact.at.local(),
                    // Older rows can only attest to the intact original group. Never infer
                    // a smaller signed group from today's exclusions.
                    originalSite = site.copy(stepId = step.id, receipts = joins, responseAt = fact.at, successfulCalls = successful,
                        replayGroup = if (fact.withoutInput) null else fact.replayGroup ?: question?.group),
                    stepCount = number, committedPartCount = parts.size,
                    stopReason = if (fact === last) reason else AssistantStopReason.COMPLETED,
                    executionSegments = if (parts.isEmpty()) emptyList() else listOf(
                        ExecutionSegment(0, parts.size, step.source,
                            userAnchor = if (fact.withoutInput) null else fact.replayInput ?: question?.last,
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
        if (isEmpty()) add(UIMessage(id, MessageRole.ASSISTANT, emptyList(),
            originalSite = site.copy(answerCursor = originals.lastOrNull() is ExecutionStart && originals.none { it is ModelAttempt }),
            createdAt = (originals.firstOrNull()?.at ?: Instant.fromEpochMilliseconds(0)).local(),
            committedPartCount = 0, stopReason = reason))
    }
}
