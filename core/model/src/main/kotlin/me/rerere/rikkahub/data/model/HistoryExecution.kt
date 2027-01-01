package me.rerere.rikkahub.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ExecutionSource
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** A run is scoped to the selected prefix and the actual connection, not a future model choice. */
@Serializable
@SerialName("execution")
data class ExecutionStart(
    val conversationId: Uuid,
    val source: ExecutionSource,
    val position: Int,
    val branchKey: String,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
    // A diagnostic may regenerate a *personal* question. Resuming this answer cannot lift that limit.
    val diagnostic: Boolean = false,
) : HistoryOriginal

/** The only salvaged preview is readable first-step text. Never a response or a breakpoint. */
@Serializable
@SerialName("settled")
data class ExecutionEnd(
    val executionId: Uuid,
    val reason: AssistantStopReason,
    val interruptedText: String? = null,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
) : HistoryOriginal {
    init {
        require(interruptedText == null || reason == AssistantStopReason.ERROR || reason == AssistantStopReason.CANCELLED)
    }
}

/** Write-ahead fence. Without a response or failure the outcome is unknown, not proof of delivery.
 * Explicit negative keys occupy a disjoint namespace from Room's auto-generated usage rows. */
@Serializable
@SerialName("attempt")
data class ModelAttempt(
    val stepId: Uuid,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
) : HistoryOriginal {
    val usageRecordId get() = id.toLongs { high, _ -> high or Long.MIN_VALUE }
}

@Serializable
@SerialName("attempt_failure")
data class AttemptFailure(
    val attemptId: Uuid,
    val progress: Progress,
    val cancelled: Boolean,
    val httpStatus: Int? = null,
    val serviceCode: String? = null,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
) : HistoryOriginal {
    enum class Progress { NOT_SENT, OUTCOME_UNKNOWN, REJECTED, OUTPUT_RECEIVED }
}

/** Never replay an invocation with a durable dispatch fence but no paired receipt. */
@Serializable
@SerialName("dispatch")
data class CallDispatch(
    val executionId: Uuid,
    val callId: Uuid,
    val delegateRun: Uuid? = null,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
) : HistoryOriginal

/** A handover closes authority, not the historical question, answer or uncertainty. */
@Serializable
@SerialName("retired")
data class RetiredCall(
    val callId: Uuid,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
) : HistoryOriginal

/** Mutable inbox, stored with the candidate but never traversed as historical inputs. */
@Serializable
data class PendingSupplement(
    val input: HistoryInput,
    val executionId: Uuid,
    val revision: Int = 0,
    val returned: Boolean = false,
) {
    init {
        require(input.origin == InputOrigin.User && revision >= 0)
    }
}

val MessageNode.selectedCandidate get() = candidates?.get(selectIndex)
val HistoryCandidate.execution get() = originals.lastOrNull { it is ExecutionStart } as? ExecutionStart
val HistoryCandidate.settlement get() = originals.lastOrNull { it is ExecutionEnd || it is ExecutionStart } as? ExecutionEnd

/** Transport only. SENT includes rejections and incomplete streams; only a ModelResponse adopts inputs. */
enum class InputDelivery { NOT_SENT, UNKNOWN, SENT }

fun HistoryCandidate.delivery(step: ModelStep): InputDelivery {
    if (originals.any { it is ModelResponse && it.stepId == step.id }) return InputDelivery.SENT
    val attempts = originals.filterIsInstance<ModelAttempt>().filter { it.stepId == step.id }
    if (attempts.isEmpty()) return InputDelivery.NOT_SENT
    val failures = originals.filterIsInstance<AttemptFailure>().associateBy { it.attemptId }
    val progress = attempts.map { failures[it.id]?.progress }
    return when {
        progress.any { it == AttemptFailure.Progress.OUTPUT_RECEIVED || it == AttemptFailure.Progress.REJECTED } -> InputDelivery.SENT
        progress.all { it == AttemptFailure.Progress.NOT_SENT } -> InputDelivery.NOT_SENT
        else -> InputDelivery.UNKNOWN
    }
}

val HistoryCandidate.returnedInputs: List<HistoryInput> get() {
    val unsent = originals.filterIsInstance<ModelStep>().filter { it.supplements.isNotEmpty() && delivery(it) == InputDelivery.NOT_SENT }
        .flatMapTo(mutableSetOf()) { it.supplements }
    return originals.filterIsInstance<HistoryInput>().filter { it.id in unsent } + pending.filter { it.returned }.map { it.input }
}
