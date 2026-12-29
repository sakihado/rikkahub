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
        metadata = review?.metadata ?: declaration.metadata, interactionId = declaration.id.toString(), approvalState = approval,
        executionScope = declaration.executionScope, materialSource = declaration.materialSource,
        delegation = if (stamp == null || runId == null) stamp else stamp.copy(starts = stamp.starts + 1, runId = runId),
        stepIndex = step, followingPartCount = following, retired = retired || unknown,
        startedAt = dispatch?.at, finishedAt = result?.at, outcomeUnknown = unknown,
        // The v1 wire facade expects nonempty output. The original remains a successful empty receipt.
        output = result?.output?.ifEmpty { listOf(UIMessagePart.Text("(no output)")) }.orEmpty(),
    )
}

/** Display offsets exist only for the lifetime of this exact projection. A label is not a block. */
data class TranscriptRow(val original: UIMessage, val start: Int) {
    val end get() = start + original.parts.size
}

fun List<UIMessage>.transcriptRows(): List<TranscriptRow> {
    var offset = 0
    return map { row ->
        if (row.originalSite?.supplement == true) offset++
        TranscriptRow(row, offset).also { offset = it.end }
    }
}

/** One user operation can span several model responses and interposed user inputs. Never replay this card. */
internal fun HistoryCandidate.displayMessage(): UIMessage {
    val rows = originalRows()
    if (rows.size == 1 && rows.first().id == id && (imported != null || authored != null || !isAnswer || originals.firstOrNull() is RemoteObservation)) {
        return rows.first().copy(translation = translation, originalSite = null)
    }
    val created = (originals.firstOrNull()?.at ?: Instant.fromEpochMilliseconds(0)).toLocalDateTime(TimeZone.currentSystemDefault())
    val parts = mutableListOf<UIMessagePart>()
    val segments = mutableListOf<ExecutionSegment>()
    val supplementParts = mutableSetOf<Int>()
    var last: UIMessage? = null
    var outputStart = 0
    for ((row, start) in rows.transcriptRows()) {
        if (row.originalSite?.supplement == true) {
            supplementParts += parts.size
            parts += UIMessagePart.Text("**用户补充** · 已随请求发出")
            for (i in 0 until row.parts.size) supplementParts += parts.size + i
        }
        parts.addAll(row.parts)
        if (row.role != MessageRole.ASSISTANT || row.stepCount == null) continue
        outputStart = start
        segments += row.executionSegments.map { it.copy(start = start, endExclusive = parts.size, originalStart = start) }
        last = row
    }
    val end = settlement
    return UIMessage(
        id, MessageRole.ASSISTANT, parts, createdAt = created, executionSegments = segments,
        finishedAt = end?.at?.toLocalDateTime(TimeZone.currentSystemDefault()), translation = translation,
        annotations = rows.flatMap { it.annotations }, stepCount = last?.stepCount ?: 0, outputStart = outputStart,
        lastUsage = last?.lastUsage, usage = rows.reportedUsage(), committedPartCount = if (end?.interruptedText != null) 0 else parts.size,
        stopReason = end?.reason ?: AssistantStopReason.RUNNING, windowKey = last?.windowKey,
        estimatedInput = last?.estimatedInput, newInputMedia = last?.newInputMedia == true,
        emptyRequestSource = last?.emptyRequestSource, supplementPartIndices = supplementParts,
    )
}

private val interrupted = setOf(AssistantStopReason.ERROR, AssistantStopReason.CANCELLED, AssistantStopReason.TRUNCATED)

/** Sum adopted steps, never retry attempts or intervening supplements. Missing is not zero. */
fun Iterable<UIMessage>.reportedUsage(): TokenUsage? {
    var total: TokenUsage? = null
    var missing = false
    for (row in this) {
        if (row.role != MessageRole.ASSISTANT) continue
        if (row.usage != null) total = total.sum(row.usage)
        else if ((row.stepCount ?: 0) > 0 || row.parts.isNotEmpty() && row.stopReason !in interrupted) missing = true
    }
    return if (missing) total?.copy(partial = true, details = null) else total
}
