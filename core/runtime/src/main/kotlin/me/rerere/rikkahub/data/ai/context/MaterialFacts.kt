package me.rerere.rikkahub.data.ai.context

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.model.ContextSource
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.TrimmedOutput

/** A batch belongs to one immutable response, never to the provider's call id. */
data class BatchKey(val messageId: Uuid, val step: Int?, val fallback: Int)

enum class MaterialUse { DUPLICATE, SUPERSEDED, PROCESSED, HISTORICAL, ORDINARY, ACTIVE }
enum class UseSignal {
    DUPLICATE, SUPERSEDED, CLOSED_PHASE, HISTORY_COPY, ATTACHMENT, COMPARISON, FULL_READ,
    RECENT_ACCESS, RECALLED, EXPLICIT, PROCESSED,
}

enum class Protection { WITHHELD, PIN, ONCE, DECISION, UNSETTLED, IRRECOVERABLE, PARALLEL, UNCERTAIN, PROTOCOL }
enum class Presentation { ORIGINAL, PREVIEW, SUMMARY, COVERED, RESULT_REFERENCE, SHORT_RECORD, COMPACT_INDEX, OMITTED, WITHHELD, RECEIPT, EVIDENCE, ABSENT, DECISION_REFERENCE }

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
    val carriesArguments: Boolean,
    val carriesResult: Boolean = false,
    val evidenceOnly: Boolean = false,
)

/** Advice cannot change visibility, batch membership or a hard protection. */
fun interface InformationPolicy {
    fun assess(signals: Set<UseSignal>): MaterialUse

    fun redundant(use: MaterialUse) = use < MaterialUse.ORDINARY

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
                UseSignal.PROCESSED in signals -> MaterialUse.PROCESSED
                UseSignal.SUPERSEDED in signals -> MaterialUse.SUPERSEDED
                UseSignal.RECENT_ACCESS in signals -> MaterialUse.ACTIVE
                UseSignal.CLOSED_PHASE in signals || UseSignal.HISTORY_COPY in signals -> MaterialUse.HISTORICAL
                else -> MaterialUse.ORDINARY
            }
        }
    }
}

/** A complete following business response is an opportunity to analyse the preceding result.
 * Never use token growth as a clock. Extend the reference period where recovery is uncertain.
 * This advice never overrides a user's explicit minimum or independent active signals. */
fun adaptiveBatches(
    timeline: List<BatchKey>, policy: ConversationContextPolicy, recoverable: (BatchKey) -> Boolean,
): Set<BatchKey> = buildSet {
    val referenceAge = when {
        policy.triggerTokens <= 0 -> 2
        policy.targetPercent >= 90 -> 1
        policy.targetPercent <= 70 -> 3
        else -> 2
    }
    for ((age, key) in timeline.asReversed().take(8).withIndex()) {
        if (age <= referenceAge || !recoverable(key)) add(key)
    }
}

/** Derived from the committed branch on demand, not a stored quota or another model step. */
fun progressReminderDue(explorations: Int) = explorations > 0 && explorations % 6 == 0
