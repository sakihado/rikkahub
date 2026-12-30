package me.rerere.rikkahub.data.ai.context

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.model.ContextSource
import me.rerere.rikkahub.data.model.TrimmedOutput

/** A batch belongs to one immutable response, never to the provider's call id. */
data class BatchKey(val messageId: Uuid, val step: Int?, val fallback: Int)

enum class MaterialUse { DUPLICATE, SUPERSEDED, HISTORICAL, ORDINARY, ACTIVE }
enum class UseSignal {
    DUPLICATE, SUPERSEDED, CLOSED_PHASE, HISTORY_COPY, ATTACHMENT, COMPARISON, FULL_READ,
    RECENT_ACCESS, RECALLED, EXPLICIT,
}

enum class Protection { WITHHELD, PIN, ONCE, DECISION, UNSETTLED, IRRECOVERABLE, PARALLEL, UNCERTAIN, PROTOCOL }
enum class Presentation { ORIGINAL, PREVIEW, SUMMARY, COVERED, RESULT_REFERENCE, SHORT_RECORD, COMPACT_INDEX, OMITTED, WITHHELD }

data class MaterialFact(
    val source: ContextSource,
    val batch: BatchKey?,
    val protections: Set<Protection>,
    val signals: Set<UseSignal>,
    val presentation: Presentation,
    val recoverable: Boolean,
    val previous: TrimmedOutput?,
    val canFold: Boolean,
    val anchor: Pair<Uuid?, String?>,
    val localCall: Boolean,
) {
    // A result reference still carries the arguments, even on an evidence-only replay.
    val carriesArguments get() = localCall && presentation in setOf(
        Presentation.ORIGINAL, Presentation.PREVIEW, Presentation.RESULT_REFERENCE,
    )
}

/** Advice cannot change visibility, batch membership or a hard protection. */
fun interface InformationPolicy {
    fun assess(signals: Set<UseSignal>): MaterialUse

    /** A manual minimum cannot be shortened by the replaceable automatic advice. */
    fun retainRecent(retained: Int, tokens: Int, next: Int, allowance: Int): Boolean =
        allowance > 0 && (retained == 0 || tokens.toLong() + next <= allowance)

    companion object {
        val AGENT = InformationPolicy { signals ->
            when {
                UseSignal.EXPLICIT in signals || UseSignal.RECALLED in signals -> MaterialUse.ACTIVE
                UseSignal.DUPLICATE in signals -> MaterialUse.DUPLICATE
                UseSignal.COMPARISON in signals || UseSignal.FULL_READ in signals ||
                    UseSignal.ATTACHMENT in signals -> MaterialUse.ACTIVE
                UseSignal.SUPERSEDED in signals -> MaterialUse.SUPERSEDED
                UseSignal.RECENT_ACCESS in signals -> MaterialUse.ACTIVE
                UseSignal.CLOSED_PHASE in signals || UseSignal.HISTORY_COPY in signals -> MaterialUse.HISTORICAL
                else -> MaterialUse.ORDINARY
            }
        }
    }
}
