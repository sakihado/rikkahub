package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.data.ai.history.ConversationHistoryRead
import me.rerere.rikkahub.data.model.WorkChange
import me.rerere.rikkahub.data.model.WorkDecision
import kotlin.uuid.Uuid

/** Closed wire vocabulary. Neither a request, a tool result nor an arbitrary error/code can be queued. */
@Serializable
internal data class ResearchLink(
    val conversationId: Uuid,
    val candidateId: Uuid,
    val executionId: Uuid,
    val stepId: Uuid,
    val preparationId: Uuid,
)

@Serializable
internal data class ResearchRow(val time: Long, val link: ResearchLink, val event: ResearchEvent)

internal enum class ResearchCode {
    DISABLED, APPEND, UNVERIFIED_INPUT, NOT_WORTHWHILE, SUFFICIENT, NO_SAFE_RANGE, SAME_SOURCE,
    REJECTED, PREFERENCE, HEADROOM, WINDOW, BYTES, REDUNDANCY, CLOSED_PHASE, ACTIVE_EVIDENCE,
    AGENT, HANDOFF, HANDOFF_BUDGET, HANDOFF_FAILED, INSUFFICIENT_GAIN, TRIMMED, RESTORED, REUSED,
    WAIT_BATCH, REWRITE_COST, PRICE_TIER, PROTECTED_FLOOR, GROWTH, LOCAL_ONLY,
    MANUAL, GOAL, PROTECTED, LOCAL, LIVE_USAGE, LAST_USAGE, USAGE_OUTLIER, UNKNOWN,
}

internal fun String.researchCode() = ResearchCode.entries.firstOrNull { it.name.equals(this, ignoreCase = true) }
    ?: ResearchCode.UNKNOWN

internal enum class ResearchStage {
    COMMITTED, BLOCKED, STALE, CANCELLED, NO_RECOVERY, READY, DISPATCH, RETURNED, FAILED, REJECTED,
}

@Serializable
internal sealed interface ResearchEvent {
    @Serializable @SerialName("manual")
    data class Manual(
        val preview: Boolean, val debug: Boolean, val intent: MaintenanceIntent, val scope: MaintenanceScope,
        val goal: MaintenanceGoal, val moveCompleted: Boolean, val includeActivated: Boolean,
        val includeRecent: Boolean, val toolsOnly: Boolean, val attachments: Boolean, val exceptions: Int,
    ) : ResearchEvent

    @Serializable @SerialName("prepare")
    data class Prepare(
        val policyVersion: Int, val providerId: Uuid, val modelId: Uuid, val recovery: Boolean,
        val enabled: Boolean, val preference: Int?, val keepSteps: Int, val strict: Int?, val supplements: Int,
        val allowHandoff: Boolean? = null, val targetPercent: Int? = null, val expansionPercent: Int? = null,
    ) : ResearchEvent

    @Serializable @SerialName("baseline")
    data class Baseline(
        val input: Measurement, val inputLimit: Int, val sendLimit: Int, val bodyLimit: Long,
        val window: Int?, val windowSource: WindowSource?, val providerLimit: Int?, val outputReserve: Int?,
    ) : ResearchEvent

    @Serializable @SerialName("compare")
    data class Compare(
        val candidate: Comparison, val accepted: Boolean, val gain: Long?, val cost: Long?,
        val rewrite: Int?, val horizon: Int?,
    ) : ResearchEvent

    @Serializable @SerialName("path")
    data class Path(
        val kind: Comparison, val selected: Boolean, val input: Int, val growth: Int, val horizon: Int,
        val hits: Int?, val rewrite: Int?, val tier: TierExposure?, val cost: Double?, val extraReads: Double,
        val reusable: Int?, val waitingLimit: Int?, val premium: Double,
    ) : ResearchEvent

    @Serializable @SerialName("choice")
    data class Choice(
        val mode: SelectionMode?, val outcome: SelectionOutcome, val reason: ResearchCode?,
        val deferred: ResearchCode? = null, val skipped: ResearchCode? = null, val target: Int? = null,
        val protectedBatches: Int? = null, val availability: TrimAvailability? = null,
        val groups: Int? = null, val releasable: Long? = null, val relaxed: Boolean? = null,
        val localTokens: Int? = null, val handoffNet: Long? = null, val handoffCost: Long? = null,
        val pinnedOrOnce: Int? = null, val localResult: LocalResultKind? = null,
    ) : ResearchEvent

    @Serializable @SerialName("candidate")
    data class Candidate(
        val candidate: Comparison, val tokens: Int? = null, val bytes: Long? = null,
        val handoffNet: Long? = null, val handoffCost: Long? = null, val available: Boolean,
        val summaryInput: Int? = null, val summaryOutput: Int? = null,
    ) : ResearchEvent

    @Serializable @SerialName("fallback")
    data class Fallback(val originalId: Uuid, val index: Int, val version: Uuid?,
        val intended: Presentation, val effective: Presentation) : ResearchEvent

    @Serializable @SerialName("changes")
    data class Changes(val handoff: Boolean, val items: List<Change>) : ResearchEvent

    @Serializable @SerialName("decisionCopy")
    data class DecisionCopy(val originalId: Uuid, val sourceVersion: Uuid, val anchor: Uuid,
        val version: Uuid, val applied: Boolean) : ResearchEvent

    @Serializable @SerialName("summary")
    data class Summary(val input: Measurement) : ResearchEvent

    @Serializable @SerialName("review")
    data class Review(val local: Int, val generated: Int, val accepted: Boolean, val expanded: Int? = null) : ResearchEvent

    @Serializable @SerialName("result")
    data class Result(
        val stage: ResearchStage, val outcome: ResearchCode? = null, val input: Measurement? = null,
        val projections: Int, val projectionMs: Long, val elapsedMs: Long,
        val commitMs: Int? = null, val handoffMs: Int? = null,
        val baseline: Prediction? = null, val selected: Prediction? = null, val additionalRewrite: Int? = null,
        val growth: Int? = null, val protectedUnits: Int? = null, val feedback: Recent? = null,
    ) : ResearchEvent

    @Serializable @SerialName("attempt")
    data class Attempt(
        val attemptId: Uuid, val summary: Boolean, val stage: ResearchStage,
        val input: Int? = null, val output: Int? = null, val cacheRead: Int? = null, val cacheWrite: Int? = null,
        val continued: Boolean? = null, val partial: Boolean? = null, val priceLow: Double? = null,
        val priceHigh: Double? = null, val outputCost: Double? = null,
    ) : ResearchEvent

    @Serializable @SerialName("sample")
    data class Sample(val responseId: Uuid, val report: InputReport, val reported: Int?, val cacheRead: Int?) : ResearchEvent

    @Serializable @SerialName("read")
    data class Read(val originalId: Uuid, val index: Int?, val ref: String, val offset: Int, val length: Int, val total: Int) : ResearchEvent {
        init { require(ref.matches(alias)) }
    }

    @Serializable @SerialName("processed")
    data class Processed(val originalId: Uuid, val index: Int, val status: MarkStatus) : ResearchEvent

    @Serializable @SerialName("staged")
    data class Staged(val originalId: Uuid, val index: Int, val refs: List<String>) : ResearchEvent {
        init { require(refs.all(alias::matches)) }
    }

    @Serializable @SerialName("work")
    data class Work(
        val use: WorkUse, val originalId: Uuid, val through: Int, val version: Uuid,
        val fields: Set<NoteField>, val decisionId: Uuid?, val replaces: Uuid?, val status: WorkDecision.Status?,
        val source: String?, val basis: String?, val processed: List<String> = emptyList(),
    ) : ResearchEvent {
        init { require((listOfNotNull(source, basis) + processed).all(alias::matches)) }
    }
}

private val alias = Regex("[mtpa]:[0-9a-f]{20}")

@Serializable
internal data class Change(
    val originalId: Uuid, val index: Int, val version: Uuid, val from: Presentation, val to: Presentation,
    val protections: Set<Protection>, val signals: Set<UseSignal>,
)

@Serializable
internal data class Measurement(
    val input: Int, val local: Int, val bytes: Long, val basis: ResearchCode, val reportedBase: Int?,
    val ignoredInput: Int?, val components: Components?,
)

@Serializable
internal data class Components(
    val body: Long, val promptsAndMemory: Long, val toolDefinitions: Long, val toolInput: Long,
    val toolOutput: Long, val toolEnvelope: Long, val references: Long, val indexes: Long,
    val summaries: Long, val attachments: Long, val framing: Long, val mediaMargin: Long,
)

internal fun RequestBudget.measurement() = Measurement(inputTokens, localTokens, bodyBytes, inputBasis.researchCode(),
    reportedBase, ignoredInput, costs?.run { Components(body, promptsAndMemory, toolDefinitions, toolInput, toolOutput,
        toolEnvelope, references, indexes, summaries, attachments, framing, mediaMargin) })

@Serializable
internal data class Recent(val targetPercent: Int, val steps: Int, val measured: Int, val hits: Int,
    val estimatedHits: Int, val excess: Int, val consecutive: Int)

@Serializable
internal data class Prediction(
    val low: Int, val high: Int, val common: Int?, val possibleReuse: Int?, val estimatedReuse: Int?,
    val expired: Boolean?, val block: Int?, val costLow: Double?, val costHigh: Double?,
)

// In C05 the price range is lazy. Never evaluate it just because recording is on.
private fun InputForecast.prediction() = Prediction(size.first, size.last, reuse.common, reuse.possible,
    reuse.estimate, reuse.expired, reuse.blockTokens, evaluatedCost?.low, evaluatedCost?.high)

/** One preparation, not one charge or one logical step. No business decision consumes this handle. */
internal class ContextResearch(
    private val current: () -> Boolean,
    private val offer: (ResearchEvent) -> Unit,
    private val dropped: () -> Unit,
) : PolicyObserver {
    private var projections = 0
    private var projectionMs = 0L
    private var commitMs: Int? = null
    private var handoffMs: Int? = null
    private val start = System.nanoTime()

    val active get() = current()

    fun record(event: () -> ResearchEvent) {
        if (!current()) return
        try {
            offer(event())
        } catch (_: Exception) {
            dropped()
        }
    }

    fun timing(kind: String, ms: Int) {
        when (kind) {
            "commit_ms" -> commitMs = ms
            "handoff_ms" -> handoffMs = ms
        }
    }

    fun projecting() { projections++ }
    fun measured(ms: Long) { projectionMs += ms }

    override fun evaluated(candidate: Comparison, selected: Boolean, path: PathEstimate) = record {
        with(path) { ResearchEvent.Path(candidate, selected, input, growth, horizon, hits, rewrite, tier, cost,
            extraReads, reusable, waitingLimit, premium) }
    }

    override fun compared(kind: Comparison, accepted: Boolean, gain: Long?, cost: Long?, rewrite: Int?, horizon: Int?) =
        record { ResearchEvent.Compare(kind, accepted, gain, cost, rewrite, horizon) }

    fun choice(plan: MaintenancePlan, available: Long?) {
        record {
            val option = plan.selection
            val reason = when {
                plan.reason != null -> plan.reason.researchCode()
                plan.deferred != null || plan.skipReason != null -> null
                else -> ResearchCode.APPEND
            }
            ResearchEvent.Choice(plan.window.resources.mode, option.outcome, reason,
                plan.deferred?.researchCode(), plan.skipReason?.researchCode(), plan.window.target, plan.window.batches.size,
                plan.trimAvailability, plan.candidateGroups.takeIf { available != null }, available, plan.relaxed,
                option.local.budget.localTokens, option.handoff?.netTokens, option.handoff?.cost,
                // ProtectionWindow has already grouped the units; don't query their lazy protections.
                plan.window.history.units.count { it.pinned || it.temporary }, plan.localResult)
        }
        fun changes(items: List<MaterialChange>, paid: Boolean) {
            // Only the selected delta (including a proposed handoff), never the material table.
            for (start in items.indices step 32) record {
                ResearchEvent.Changes(paid, items.subList(start, minOf(start + 32, items.size)).map { (from, to) ->
                    Change(from.source.messageId, from.source.index, Uuid.parseHex(from.source.version),
                        from.presentation, to, from.protections, from.signals)
                })
            }
        }
        changes(plan.selection.local.changes, false)
        plan.selection.handoff?.let { changes(it.changes, true) }
    }

    fun result(stage: ResearchStage, budget: RequestBudget? = null, prepared: PreparedContext? = null) = record {
        val change = budget?.comparison
        ResearchEvent.Result(stage, prepared?.record?.result?.researchCode(), budget?.measurement(), projections,
            projectionMs, elapsed(start), commitMs, handoffMs, change?.baseline?.prediction(), change?.selected?.prediction(),
            change?.additionalRewrite, change?.growth, prepared?.record?.protectedCount,
            change?.feedback?.run { Recent(preference.percent, steps, measured, hits, estimatedHits, excess, consecutive) })
    }

    fun read(page: ConversationHistoryRead) = record {
        ResearchEvent.Read(page.source.messageId, page.source.partIndex, page.source.callRef ?: page.ref,
            page.offset, page.content.length, page.totalChars)
    }

    fun attempt(id: Uuid, summary: Boolean, stage: ResearchStage, usage: TokenUsage? = null,
        continued: Boolean? = null, price: RequestCharge? = null) = record {
        ResearchEvent.Attempt(id, summary, stage, usage?.reportedInput,
            usage?.details?.output ?: usage?.completionTokens?.takeIf { it > 0 },
            usage?.details?.cacheRead ?: usage?.cachedTokens?.takeIf { it > 0 }, usage?.details?.cacheWrite,
            continued, usage?.partial, price?.input?.low, price?.input?.high, price?.output)
    }

    fun staged(id: Uuid, index: Int, refs: List<String>) = record { ResearchEvent.Staged(id, index, refs) }

    fun work(change: WorkChange, use: WorkUse, fields: Set<NoteField>) = record {
        val decision = change.patch.decision
        ResearchEvent.Work(use, change.branch.last(), change.throughParts, Uuid.parseHex(change.version), fields,
            decision?.id?.let(Uuid::parse), decision?.target?.let(Uuid::parse), decision?.status,
            (decision?.source ?: change.patch.source).takeUnless { use == WorkUse.INVALID },
            decision?.basis.takeUnless { use == WorkUse.INVALID },
            change.patch.processed.takeIf { use == WorkUse.COMMITTED }.orEmpty())
    }
}

internal enum class NoteField { GOAL, PROGRESS, CONFIRMED, PROPOSED, OPEN, ACTIVATE, RELEASE, PROCESSED, DECISION, END_PHASE }

/** Follow the resolver's own validity and replacement checks. Do not replay a tool or re-hash evidence. */
internal class NoteOrigins {
    private val fields = mutableMapOf<NoteField, WorkChange>()
    private val active = mutableMapOf<String, WorkChange>()
    private val invalid = mutableListOf<WorkChange>()

    fun invalid(change: WorkChange) { invalid += change }

    fun accepted(change: WorkChange) = with(change.patch) {
        if (decision != null) return@with
        if (endPhase) {
            fields.clear()
            active.clear()
            return@with
        }
        fun update(field: NoteField, value: String?) {
            if (value == null) return
            if (value.isBlank()) fields.remove(field) else fields[field] = change
        }
        update(NoteField.GOAL, goal)
        update(NoteField.PROGRESS, progress)
        update(NoteField.CONFIRMED, confirmed)
        update(NoteField.PROPOSED, proposed)
        update(NoteField.OPEN, open)
        activate?.split(',')?.forEach { active.putIfAbsent(it, change) }
        release?.split(',')?.forEach { active.remove(it) }
    }

    fun report(to: ContextResearch, work: SessionWork) {
        val origins = fields.values + active.values + work.decisionChanges.values
        origins.distinctBy { it.version }.forEach { change ->
            to.work(change, WorkUse.INCLUDED, buildSet {
                fields.forEach { (field, owner) -> if (owner === change) add(field) }
                if (active.containsValue(change)) add(NoteField.ACTIVATE)
                if (change.patch.decision != null) add(NoteField.DECISION)
            })
        }
        invalid.forEach { to.work(it, WorkUse.INVALID, emptySet()) }
    }
}

internal enum class MarkStatus { HELD, CANDIDATE, SELECTED }

internal enum class WorkUse { COMMITTED, INCLUDED, INVALID }

internal fun ContextResearch.committed(change: WorkChange) = with(change.patch) {
    work(change, WorkUse.COMMITTED, buildSet {
        if (goal != null) add(NoteField.GOAL)
        if (progress != null) add(NoteField.PROGRESS)
        if (confirmed != null) add(NoteField.CONFIRMED)
        if (proposed != null) add(NoteField.PROPOSED)
        if (open != null) add(NoteField.OPEN)
        if (activate != null) add(NoteField.ACTIVATE)
        if (release != null) add(NoteField.RELEASE)
        if (processed.isNotEmpty()) add(NoteField.PROCESSED)
        if (endPhase) add(NoteField.END_PHASE)
        if (decision != null) add(NoteField.DECISION)
    })
}
