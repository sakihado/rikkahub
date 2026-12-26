package me.rerere.ai.ui

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import me.rerere.ai.core.MessageRole
import kotlin.uuid.Uuid

/** A historical observation, never a connection, model selection or tool grant. */
@Serializable
data class ExecutionSource(
    val modelId: Uuid,
    val model: ModelSnapshot,
    val providerId: Uuid,
    val providerName: String,
    val protocol: String,
    val continuationKey: String,
) {
    fun sameTarget(other: ExecutionSource): Boolean = modelId == other.modelId && model.modelId == other.model.modelId &&
        providerId == other.providerId && protocol == other.protocol && continuationKey == other.continuationKey
}

/** Half-open range in the reply. Runtime notices inside a range do not belong to the model. */
@Serializable
data class ExecutionSegment(
    val start: Int,
    val endExclusive: Int,
    val source: ExecutionSource,
    // A filtered request can contain multiple slices of the same range. Never persist a projection.
    @Transient val originalStart: Int = start,
) {
    fun originalIndex(index: Int): Int = originalStart + (index - start)
}

/** A stop at the end of the committed prefix, retained when stopReason changes on resume. */
@Serializable
data class ResumePoint(val throughParts: Int, val reason: AssistantStopReason)

/** No fallback to a message label, a tool id or the currently installed models. */
fun UIMessage.executionSegmentAt(index: Int): ExecutionSegment? {
    if (role != MessageRole.ASSISTANT || index !in parts.indices || parts[index] is UIMessagePart.Notice) return null
    val committed = committedPartCount?.coerceAtMost(parts.size) ?: parts.size
    return executionSegments.singleOrNull {
        it.start >= 0 && index >= it.start && index < it.endExclusive && it.endExclusive <= committed
    }
}

fun UIMessage.executionSourceAt(index: Int): ExecutionSource? = executionSegmentAt(index)?.source

/** Request-only structural transformation. Use copy directly for in-place changes to the same
 * slots. [indexOf] maps each surviving part to the input view; null means synthetic material.
 * Split at omissions so even a second projection can still locate the original part. */
fun UIMessage.projectParts(projected: List<UIMessagePart>, indexOf: (Int) -> Int?): UIMessage {
    var output = if (executionSegments.isEmpty()) outputStart else projected.size
    val spans = if (executionSegments.isEmpty()) emptyList() else buildList {
        var active: ExecutionSegment? = null
        var start = 0
        var originalStart = 0
        var previous = -1
        fun flush(end: Int) {
            val segment = active ?: return
            add(ExecutionSegment(start, end, segment.source, originalStart))
        }
        for (i in projected.indices) {
            val index = indexOf(i) ?: -1
            val segment = executionSegmentAt(index)
            if (index == outputStart && segment != null) output = i
            if (segment !== active || index != previous + 1) {
                flush(i)
                start = i
                active = segment
                originalStart = segment?.originalIndex(index) ?: 0
            }
            previous = index
        }
        flush(projected.size)
    }
    return copy(
        parts = projected, executionSegments = spans, resumePoints = emptyList(), outputStart = output,
        lastUsage = lastUsage.takeIf { executionSegments.isEmpty() || output in projected.indices },
        // Never promote a partial preview to a dispatchable prefix on a request-only copy.
        committedPartCount = committedPartCount?.let { if (it == parts.size) projected.size else 0 },
    )
}
