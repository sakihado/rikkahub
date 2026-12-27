package me.rerere.ai.ui

import kotlinx.serialization.Serializable
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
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
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ExecutionSegment(
    val start: Int,
    val endExclusive: Int,
    val source: ExecutionSource,
    // A filtered request can contain multiple slices of the same range. Never persist a projection.
    @Transient val originalStart: Int = start,
    // The actual (non-compiler) user turn, when known. Do not reattach a signed turn to
    // another question after a branch edit, exclusion or handoff.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val userAnchor: Uuid? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val intact: Boolean = true,
    // A legacy null is unknown. Only a request observed without a real user can attest absence.
    @EncodeDefault(EncodeDefault.Mode.NEVER) val noUserAnchor: Boolean = false,
) {
    fun matchesAnchor(user: Uuid?): Boolean = userAnchor == user && (user != null || noUserAnchor)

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
    val indices = IntArray(projected.size) { indexOf(it) ?: -1 }
    var output = if (executionSegments.isEmpty()) outputStart else projected.size
    // A whole step may survive a prefix handoff. Do not invalidate every later signature
    // of a long-running source, or treat a cut *inside* a batch as a step boundary.
    fun boundary(index: Int): Boolean {
        if (index <= 0 || index >= parts.size) return true
        if (parts[index - 1] is UIMessagePart.Notice || parts[index] is UIMessagePart.Notice) return true
        var previous = index - 1
        while (previous >= 0 && parts[previous] !is UIMessagePart.Tool) previous--
        val call = parts.getOrNull(previous) as? UIMessagePart.Tool ?: return false
        return call.stepIndex != null && call.isExecuted && previous + 1 + call.followingPartCount == index &&
            (parts[index] as? UIMessagePart.Tool)?.stepIndex != call.stepIndex
    }
    val spans = if (executionSegments.isEmpty()) emptyList() else buildList {
        var active: ExecutionSegment? = null
        var start = 0
        var originalStart = 0
        var previous = -1
        fun flush(end: Int) {
            val segment = active ?: return
            val first = indices[start]
            val last = indices[end - 1]
            val intact = segment.intact &&
                (first == segment.start || boundary(first)) &&
                (last + 1 == segment.endExclusive || boundary(last + 1))
            add(segment.copy(start = start, endExclusive = end, originalStart = originalStart, intact = intact))
        }
        for (i in projected.indices) {
            val index = indices[i]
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
    // Preserve lost *siblings*, not their contents. A filtered batch is not a smaller
    // native batch, even for protocols which don't need a signature.
    val partial = if (projected.size == parts.size && indices.indices.all { indices[it] == it } ||
        projected.none { it is UIMessagePart.Tool }) partialToolSteps else {
        val kept = indices.toHashSet()
        val visible = projected.filterIsInstance<UIMessagePart.Tool>().mapTo(hashSetOf()) { it.stepIndex }
        partialToolSteps + parts.indices.filter {
            val tool = parts[it] as? UIMessagePart.Tool
            it !in kept && tool != null && tool.isLocallyOwned && tool.stepIndex in visible
        }.map { (parts[it] as UIMessagePart.Tool).stepIndex }
    }
    return copy(
        partialToolSteps = partial,
        annotations = projectedAnnotations(indices),
        parts = projected, executionSegments = spans, resumePoints = emptyList(), outputStart = output,
        emptyRequestSource = null, previewSource = null,
        lastUsage = lastUsage.takeIf { executionSegments.isEmpty() || output in projected.indices },
        // Never promote a partial preview to a dispatchable prefix on a request-only copy.
        committedPartCount = committedPartCount?.let { if (it == parts.size) projected.size else 0 },
    )
}
