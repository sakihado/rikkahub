package me.rerere.ai.ui

import me.rerere.ai.core.MessageRole

fun UIMessage.canContinueFromBreakpoint(): Boolean {
    if (role != MessageRole.ASSISTANT || stopReason !in setOf(
            AssistantStopReason.ERROR, AssistantStopReason.CANCELLED, AssistantStopReason.STEP_LIMIT,
            AssistantStopReason.TRUNCATED,
        )) return false
    val count = committedPartCount ?: return false
    if (count !in 1..parts.size) return false
    return parts.take(count).any { it is UIMessagePart.Tool && it.isLocallyOwned || it is UIMessagePart.Notice }
}

/** Keep the committed prefix verbatim, except for interrupted local execution. Never infer a
 * checkpoint from legacy messages or from a parseable partial tool call. */
fun UIMessage.prepareForResume(): UIMessage? {
    if (!canContinueFromBreakpoint()) return null
    val prefix = parts.take(checkNotNull(committedPartCount)).map { part ->
        if (part is UIMessagePart.Tool && part.isLocallyOwned && (part.isInterrupted || !part.isExecuted)) part.copy(
            output = emptyList(),
            isInterrupted = false,
            approvalState = if (part.outcomeUnknown) ToolApprovalState.Pending else part.approvalState,
        ) else part
    }
    val pending = prefix.any { it is UIMessagePart.Tool && it.isPending }
    // One boundary per interrupted prefix, even when repeated resume attempts fail before output.
    val points = resumePoints.filter { it.throughParts < prefix.size } + ResumePoint(prefix.size, checkNotNull(stopReason))
    return copy(
        parts = prefix, annotations = committedAnnotations(), finishedAt = null, resumePoints = points,
        executionSegments = executionSegments.filter { it.endExclusive <= prefix.size },
        stopReason = if (pending) AssistantStopReason.AWAITING_APPROVAL else AssistantStopReason.RUNNING,
    )
}

/** Editing/sending a new turn must not upload a half-received tool batch as history. Leave
 * partial first-turn plain text readable; this is a wire projection, not a UI mutation. */
fun UIMessage.withoutUncommittedPreview(): UIMessage {
    val count = committedPartCount ?: return this
    if (count !in 0 until parts.size || stopReason !in setOf(AssistantStopReason.ERROR,
            AssistantStopReason.CANCELLED, AssistantStopReason.TRUNCATED)) return this
    if (count == 0 && parts.all { it is UIMessagePart.Text || it is UIMessagePart.Reasoning }) {
        return if (annotations.isEmpty()) this else copy(annotations = emptyList())
    }
    return copy(parts = parts.take(count), annotations = committedAnnotations(),
        executionSegments = executionSegments.filter { it.endExclusive <= count })
}
