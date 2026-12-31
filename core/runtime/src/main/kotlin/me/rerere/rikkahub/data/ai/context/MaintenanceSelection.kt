package me.rerere.rikkahub.data.ai.context

/** Origins (including debug) are not permissions. Recovery may only change a local view. */
enum class SelectionMode { AUTOMATIC, MANUAL, TRIM, HANDOFF, AGENT, RECOVERY }

class ResourceSnapshot(
    baseline: RequestBudget,
    val mode: SelectionMode,
    val trigger: Int,
    val requested: Int?,
    val rejected: Boolean,
    running: Lazy<List<Long>>,
    val closedPhase: Boolean,
    val canMeasure: Boolean,
    val canReuse: Boolean,
    val attachments: Boolean,
    val attachmentsOnly: Boolean,
    val lastUnproductive: String?,
    val preview: Boolean = false,
    val targetPercent: Int = 75,
    val expansionPercent: Int = 0,
    val allowHandoff: Boolean = true,
    val outlook: InputOutlook? = null,
    val canRestore: Boolean = true,
    redundancy: Lazy<Boolean> = lazyOf(true),
    // A user-selected task has its own stopping point, not a forecast or a waterline.
    val directed: Boolean = false,
) {
    val baseline = baseline.forSelection()
    val running by running
    val hasRedundancy by redundancy
    val online get() = baseline.scope == MeasurementScope.COMPILED_REQUEST
    val explicit get() = mode == SelectionMode.HANDOFF || mode == SelectionMode.AGENT
    val smart get() = !explicit && mode != SelectionMode.TRIM
    val automatic get() = mode == SelectionMode.AUTOMATIC || mode == SelectionMode.RECOVERY
    val high = minOf(trigger.takeIf { !directed && it > 0 } ?: Int.MAX_VALUE, baseline.inputLimit,
        if (rejected) baseline.inputTokens else Int.MAX_VALUE)

    // A speculative estimate, a soft preference or a manual size goal cannot lift protection.
    fun emergency(now: RequestBudget) = online && automatic &&
        (!now.canSendChat || rejected && now.inputTokens >= baseline.inputTokens)
}

/** Planning limits are not dispatch limits. A capacity-only strategy needs no forecast. */
class SelectionTargets(val input: ResourceSnapshot, private val runway: Int = 0) {
    val target = input.requested?.coerceAtLeast(0) ?: minOf(input.baseline.inputTokens, input.high - minOf(runway, input.high / 3))
    val emergencyTarget = if (input.rejected) target else input.baseline.inputLimit - runway
    // A burst of tool output changes runway, not the reference value of a complete exchange.
    val recentBudget = if (input.directed) 4096 else minOf(4096, (input.high - 1024).coerceAtLeast(0))
    fun remaining(now: RequestBudget) = now.inputLimit - runway - now.inputTokens
    fun pressure(now: RequestBudget): String? = when {
        input.requested != null -> if (now.inputTokens > target) "goal" else null
        now.bodyBytes > now.bodyLimit -> "bytes"
        !now.fits -> "window"
        input.rejected && now.inputTokens >= input.baseline.inputTokens -> "rejected"
        remaining(now) < 0 -> "headroom"
        input.trigger > 0 && (now.inputTokens > input.trigger || !input.automatic && now.inputTokens == input.trigger) -> "preference"
        else -> null
    }
}

/** Offers have identity only for one preparation. The host retains their projections and original slots. */
data class MaterialChange(val from: MaterialFact, val to: Presentation)
class TrimGroup(
    val changes: List<MaterialChange>,
    val savedTokens: Long,
    val savedBytes: Long,
    val priority: MaterialUse,
    val redundant: Boolean,
    val soft: Boolean,
)
private fun RequestBudget.forSelection() = copy(costs = costs?.copy(), localMedia = emptyMap())

class LocalOption(budget: RequestBudget, val changes: List<MaterialChange> = emptyList()) {
    val budget = budget.forSelection()
}
class HandoffOption(
    val base: LocalOption,
    val changes: List<MaterialChange>,
    val netTokens: Long,
    val cost: Long,
    val relievesLimits: Boolean,
    val source: String?,
    val summaryInput: Int? = null,
    val summaryOutput: Int? = null,
    val projectedPrefix: InputPrefix? = null,
) {
    // With no output quote, keep a margin for framing, generation and a possible lookup.
    internal val uncertainty get() = summaryOutput?.let { maxOf(2560L, it / 2L) } ?: 0L
}

/** Observations contain only decisions already made. Never ask an offer to materialize for tracing. */
enum class Comparison { UNCHANGED, REDUNDANCY, TRIM_ESTIMATE, TRIM, REUSE, HANDOFF, RESTORE }

fun interface PolicyObserver {
    fun evaluated(candidate: Comparison, selected: Boolean, path: PathEstimate) {}
    fun compared(kind: Comparison, accepted: Boolean, gain: Long?, cost: Long?, rewrite: Int?, horizon: Int?)
}

/** Only local queries and remeasurement, never generation, dispatch or persistence. */
interface MaintenanceCandidates {
    val observer: PolicyObserver? get() = null
    val materials: List<MaterialFact> get() = emptyList()
    val original: LocalOption
    suspend fun trims(): List<TrimGroup>
    suspend fun trim(base: LocalOption, groups: List<TrimGroup>): LocalOption?
    suspend fun omit(base: LocalOption, need: Long?): LocalOption
    suspend fun reuse(base: LocalOption, borrow: Boolean): LocalOption?
    suspend fun restore(base: LocalOption, room: Int): LocalOption?
    suspend fun handoff(base: LocalOption, target: Int?, borrow: Boolean, closed: Boolean): HandoffOption?
}

enum class SelectionOutcome { UNCHANGED, LOCAL, HANDOFF, DEFERRED, UNREACHABLE }
data class Selection(
    val local: LocalOption,
    val handoff: HandoffOption? = null,
    val reason: String? = null,
    val deferred: String? = null,
    val skipped: String? = null,
    val attempted: String? = null,
    val relaxed: Boolean = false,
) {
    val outcome get() = when {
        handoff != null -> SelectionOutcome.HANDOFF
        local.changes.isNotEmpty() -> SelectionOutcome.LOCAL
        skipped != null || local.budget.scope == MeasurementScope.COMPILED_REQUEST &&
            !local.budget.canSendChat -> SelectionOutcome.UNREACHABLE
        deferred != null -> SelectionOutcome.DEFERRED
        else -> SelectionOutcome.UNCHANGED
    }
}

/** An ordered set of legal reversals, not a reference to the host or a request. */
class Restoration(val tokens: Long, val position: Int, val index: Int, val stage: Boolean,
    val requires: Set<Restoration> = emptySet())

interface ResourcePolicy {
    /** No automatic retention trade-off is required of an alternative policy. */
    fun restore(options: List<Restoration>, room: Int): List<Restoration> = emptyList()
    fun considerPhase(net: Long, relieves: Boolean, chat: RequestBudget): Boolean = true
    fun targets(input: ResourceSnapshot): SelectionTargets = SelectionTargets(input)
    suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection
    fun review(input: ResourceSnapshot, base: RequestBudget, result: RequestBudget): Boolean =
        acceptGenerated(input.mode, base, result)
    fun acceptGenerated(mode: SelectionMode, base: RequestBudget, result: RequestBudget): Boolean = false
}

/** Only the immutable chat send ceiling is mandatory here. The independent summary
 * request has already been checked against its own full capacity before generation. */
fun ResourcePolicy.reviewChat(input: ResourceSnapshot, base: RequestBudget, result: RequestBudget): Boolean =
    result.scope == MeasurementScope.COMPILED_REQUEST && result.canSendChat &&
        review(input, base.forSelection(), result.forSelection())
