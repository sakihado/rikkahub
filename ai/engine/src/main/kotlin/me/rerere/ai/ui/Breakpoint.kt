package me.rerere.ai.ui

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.ApprovalGate
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.util.json

/** The resolved local run, not a new selection or an authorization. Legacy rows without
 * segments can only prove continuity through the existing per-capability binding. */
class ResumeTarget(private val source: ExecutionSource, private val tools: List<Tool>) {
    /** An approval (or an automatic continuation) must never start a different execution. */
    fun requireOwnership(message: UIMessage) {
        for ((index, part) in message.parts.withIndex()) {
            if (part !is UIMessagePart.Tool || !part.needsLocalHandling) continue
            check(owns(message, index, part)) { "Execution target changed. Continue explicitly to hand over the reply." }
        }
    }

    internal fun owns(message: UIMessage, index: Int, call: UIMessagePart.Tool): Boolean {
        val origin = message.executionSegmentAt(index)
        if (origin != null) return origin.ownedBy(source)
        if (message.executionSegments.isNotEmpty()) return false
        val tool = tools.firstOrNull { it.name == call.toolName } ?: return false
        val delegation = call.delegation
        if (delegation != null) return delegation.scope == tool.delegation?.binding(message.id, call)
        return call.executionScope != null && call.executionScope == tool.executionScope
    }
}

private fun ExecutionSegment.ownedBy(target: ExecutionSource) = intact && source.sameTarget(target)

/** An unresolved legacy binding is not proof of a switch. Only the real executor table
 * can validate it; a different recorded model can rule out continuity, never grant it. */
fun UIMessage.requiresHandover(target: ExecutionSource): Boolean {
    if (executionSegments.isEmpty()) return legacyModelId != null && legacyModelId != target.modelId
    return parts.indices.any { index ->
        val call = parts[index] as? UIMessagePart.Tool
        call?.isPending == true && executionSegmentAt(index)?.ownedBy(target) != true
    }
}

fun UIMessage.canContinueFromBreakpoint(includePending: Boolean = false): Boolean {
    if (role != MessageRole.ASSISTANT) return false
    val awaiting = includePending && stopReason == AssistantStopReason.AWAITING_APPROVAL
    if (!awaiting && stopReason !in setOf(
            AssistantStopReason.ERROR, AssistantStopReason.CANCELLED, AssistantStopReason.STEP_LIMIT,
            AssistantStopReason.TRUNCATED,
        )) return false
    val count = committedPartCount ?: return false
    if (count !in 1..parts.size) return false
    return (0 until count).any { index ->
        val part = parts[index]
        if (awaiting) part is UIMessagePart.Tool && part.isPending
        else part is UIMessagePart.Tool && part.isLocallyOwned || part is UIMessagePart.Notice
    }
}

/** Never infer a checkpoint from parseable preview arguments. A handover closes individual
 * outstanding calls BEFORE planning, including interrupted placeholders with synthetic output.
 * No subsequent resume (even back on the original model) may revive those authorizations. */
fun UIMessage.prepareForResume(target: ResumeTarget? = null): UIMessage? {
    if (!canContinueFromBreakpoint(includePending = target != null)) return null
    val prefix = parts.take(checkNotNull(committedPartCount)).mapIndexed { index, part ->
        if (part !is UIMessagePart.Tool || !part.isLocallyOwned || part.retired ||
            part.isExecuted && !part.isInterrupted) return@mapIndexed part
        if ((target != null && !target.owns(this, index, part)) || !part.hasCompleteCall()) {
            return@mapIndexed part.copy(retired = true)
        }
        val restored = part.copy(output = emptyList(), isInterrupted = false)
        if (restored.outcomeUnknown) ApprovalGate.awaitDecision(restored) else restored
    }
    // Selecting the same target is not a decision on a live approval card.
    if (stopReason == AssistantStopReason.AWAITING_APPROVAL && prefix == parts) return this
    val pending = prefix.any { it is UIMessagePart.Tool && it.isPending }
    // One boundary per interrupted prefix, even when repeated resume attempts fail before output.
    val points = resumePoints.filter { it.throughParts < prefix.size } + ResumePoint(prefix.size, checkNotNull(stopReason))
    return copy(
        parts = prefix, annotations = committedAnnotations(), finishedAt = null, resumePoints = points,
        executionSegments = executionSegments.filter { it.endExclusive <= prefix.size },
        stopReason = if (pending) AssistantStopReason.AWAITING_APPROVAL else AssistantStopReason.RUNNING,
    )
}

internal fun UIMessagePart.Tool.hasCompleteCall() = toolName.isNotBlank() && runCatching {
    json.parseToJsonElement(input.ifBlank { "{}" }) is JsonObject
}.getOrDefault(false)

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
