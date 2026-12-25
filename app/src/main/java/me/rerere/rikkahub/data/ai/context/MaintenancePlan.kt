package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.AttachmentSize
import me.rerere.ai.util.HistoryTrimStats
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.routeKey
import me.rerere.rikkahub.data.model.ContextSource

/** Opaque, in-memory binding of a confirmation to its actual inputs. Kept out of context_state. */
internal fun ContextHistory.maintenanceVersion(model: Model?, provider: ProviderSetting?): String {
    val route = if (model != null && provider != null) LocalExecutionTarget(model, provider, false).routeKey() else null
    return fingerprint(buildString {
        append(branchVersion).append(':').append(state.policy).append(':').append(route).append(':').append(model?.id)
        append(':').append(model?.inputCapacity()).append(':').append(model?.requestSizeLimitMb)
        for (message in branch) {
            append(':').append(message.version()).append(':').append(message.committedPartCount)
            append(':').append(message.stopReason).append(':').append(message.ignoreGoogleThoughtSignatures)
        }
    })
}

internal fun ContextHistory.requireConfirmed(version: String?, model: Model?, provider: ProviderSetting?) {
    if (version != null && version != maintenanceVersion(model, provider)) {
        throw ContextStateException("STALE_MAINTENANCE", "维护范围或模型已变化，请重新确认")
    }
}

internal enum class MaintenanceOrigin { AUTOMATIC, USER, AGENT, DEBUG }
internal enum class MaintenanceIntent { SMART, TRIM_ONLY, HANDOFF }

internal enum class MaintenanceDecision {
    TRIM, HANDOFF, KEEP, PIN, ONCE, DECISION, INCOMPLETE, PROTOCOL, ACTIVE, COVERED, RECENT_BATCH, RECENT_TURN, CURRENT, OUTSIDE_RANGE,
}

/** One transient proposal, including the already measured trim fallback. No session, tools or model client. */
internal class MaintenancePlan(
    val origin: MaintenanceOrigin,
    val intent: MaintenanceIntent,
    val window: ProtectionWindow,
    val stats: HistoryTrimStats,
    val targets: List<TrimmableStepSize>,
    val candidate: ContextHistory,
    val measured: PreparedModelRequest?,
    val handoff: HandoffPlan?,
    val estimatedNetTokens: Long,
    val candidateGroups: Int,
    val afterTrim: Int,
    val relaxed: Boolean,
    val attempted: String?,
    val skipReason: String?,
    val attachments: List<AttachmentSize>,
) {
    val requiresModel get() = handoff != null

    // Materialize only when inspecting a plan. Never localize a part via filtered indices or provider call IDs.
    val decisions by lazy {
        val trims = targets.mapTo(mutableSetOf()) { it.messageId to it.partIndex }
        trims += attachments.map { it.messageId to it.partIndex }
        val covered = handoff?.slices.orEmpty().associate { it.messageId to it.parts.toSet() }
        val history = window.history
        val current = history.modelBranch.drop(window.current).mapTo(mutableSetOf()) { it.id }
        history.units.associate { unit ->
            val reason = when {
                covered[unit.messageId]?.contains(unit.index) == true -> MaintenanceDecision.HANDOFF
                (unit.messageId to unit.index) in trims -> MaintenanceDecision.TRIM
                unit.pinned -> MaintenanceDecision.PIN
                unit.temporary -> MaintenanceDecision.ONCE
                unit.part.decision -> MaintenanceDecision.DECISION
                unit.part.incomplete -> MaintenanceDecision.INCOMPLETE
                unit.covered -> MaintenanceDecision.COVERED
                unit.messageId in window.kept -> MaintenanceDecision.KEEP
                window.material(unit) == MaterialUse.ACTIVE -> MaintenanceDecision.ACTIVE
                unit.hard || unit.canTrim && !window.permitsTrim(unit) -> MaintenanceDecision.PROTOCOL
                unit.batch in window.batches -> MaintenanceDecision.RECENT_BATCH
                unit.messageId in current -> MaintenanceDecision.CURRENT
                unit.messageId in window.recent -> MaintenanceDecision.RECENT_TURN
                else -> MaintenanceDecision.OUTSIDE_RANGE
            }
            ContextSource(unit.messageId, unit.index, unit.part.version()) to reason
        }
    }
}

/** A preview uses local estimates only. Running preparation supplies its real projector for trim remeasurement. */
internal suspend fun ContextHistory.planMaintenance(
    origin: MaintenanceOrigin,
    intent: MaintenanceIntent,
    provider: ProviderSetting?,
    keep: Int = 0,
    instructions: String = "",
    model: Model = Model(),
    budget: RequestBudget? = null,
    remeasure: (suspend (ContextHistory) -> PreparedModelRequest)? = null,
    attachmentsOnly: Boolean = false,
    range: HandoffRange? = null,
    onFailure: (Exception) -> Unit = { throw it },
): MaintenancePlan {
    val initial = budget ?: RequestBudget(
        if (intent == MaintenanceIntent.SMART) ContextProjection(this).historyTokens() else 0,
        model.inputCapacity(strict = state.policy.strictInputTokens).available, 0, Long.MAX_VALUE,
    )
    val window = ProtectionWindow(this, initial, keep)
    val smart = intent == MaintenanceIntent.SMART
    require(range == null || intent == MaintenanceIntent.HANDOFF)
    require(!attachmentsOnly || intent == MaintenanceIntent.TRIM_ONLY)
    val attachments = if (attachmentsOnly) window.attachmentTargets(provider, model) else emptyList()
    val stats = if (attachmentsOnly || intent == MaintenanceIntent.HANDOFF) HistoryTrimStats.Empty else trimStats(provider)
    val groups = ContextPlanner.trim(window, trimCandidates(stats))
    val targets = mutableListOf<TrimmableStepSize>()
    var candidate = this
    var measured: PreparedModelRequest? = null
    var current = initial
    fun batch(step: TrimmableStepSize) = units(step.messageId)[step.partIndex].batch
    suspend fun trim(soft: Boolean) {
        val remaining = groups.filter { group ->
            val key = batch(group.first())
            window.soft(key) == soft && (!soft || key != window.latest)
        }.iterator()
        while (remaining.hasNext() && (!smart || current.inputTokens > window.target || !current.fits)) {
            val selected = mutableListOf<TrimmableStepSize>()
            var tokens = current.inputTokens.toLong() - window.target
            var bytes = (current.bodyBytes - current.bodyLimit).coerceAtLeast(0)
            do {
                for (step in remaining.next()) {
                    tokens -= step.savedTokens
                    bytes -= step.savedBytes
                    selected += step
                }
            } while (remaining.hasNext() && (!smart || tokens > 0 || bytes > 0))
            if (selected.isEmpty()) break
            // Ownership follows intent, not whether the trigger came from a debug or UI surface.
            val next = candidate.trimmed(selected, manual = intent == MaintenanceIntent.TRIM_ONLY)
            val tested = if (smart) remeasure?.invoke(next) else null
            if (tested != null && !tested.budget.improves(current)) break
            current = tested?.budget ?: current.copy(
                inputTokens = (tokens + window.target).coerceAtLeast(0).toInt(),
                bodyBytes = (current.bodyBytes - selected.sumOf { it.savedBytes }).coerceAtLeast(0),
            )
            measured = tested
            targets += selected
            candidate = next
            if (soft && current.fits) break
        }
    }
    if (intent != MaintenanceIntent.HANDOFF) trim(false)
    var relaxed = false
    var attempted: String? = null
    var skipReason: String? = null
    var handoff: HandoffPlan? = null
    if (intent == MaintenanceIntent.HANDOFF) {
        handoff = handoffPlan(window, explicit = true, budget = HandoffBudget(
            model, provider, strictInputTokens = state.policy.strictInputTokens,
        ), instructions = instructions, range = range)
    } else if (smart && window.needsHandoffAfterTrim(current)) {
        try {
            fun capacity() = HandoffBudget(model, provider, current, window.target, state.policy.strictInputTokens)
            val normal = capacity()
            handoff = candidate.handoffPlan(window, budget = normal, instructions = instructions)
            if (!current.fits && (handoff == null || !normal.canRelieveLimits(handoff, current))) {
                relaxed = true
                trim(true)
                // A hard limit may borrow soft protection, but restore it as soon as the trim suffices.
                handoff = if (window.needsHandoffAfterTrim(current)) {
                    candidate.handoffPlan(window, relax = !current.fits, budget = capacity(), instructions = instructions)
                } else null
            }
            if (handoff != null) {
                attempted = fingerprint(handoff.projection.messages.joinToString { "${it.id}:${it.version()}" } +
                    window.high + instructions)
                if (current.fits && state.lastUnproductiveSource == attempted) {
                    skipReason = "same_source"
                    handoff = null
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (!current.fits) throw error
            handoff = null
            skipReason = "handoff_failed"
            onFailure(error)
        }
    }
    currentCoroutineContext().ensureActive()
    val saved = if (measured == null) {
        targets.sumOf { it.savedTokens }
    } else initial.inputTokens.toLong() - current.inputTokens
    return MaintenancePlan(origin, intent, window, stats, targets, candidate, measured, handoff,
        saved + (handoff?.estimatedNetTokens ?: 0L), groups.size, current.inputTokens, relaxed, attempted, skipReason, attachments)
}

internal fun RequestBudget.improves(previous: RequestBudget) =
    if (previous.bodyBytes > previous.bodyLimit) bodyBytes < previous.bodyBytes else inputTokens < previous.inputTokens
