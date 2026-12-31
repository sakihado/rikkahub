package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.AttachmentSize
import me.rerere.ai.util.HistoryTrimStats
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.ai.util.isDerivedReceipt
import me.rerere.rikkahub.data.model.ContextSource

/** Opaque, in-memory binding of a confirmation to its actual inputs. Kept out of context_state. */
internal fun ContextHistory.maintenanceVersion(model: Model?, requestKey: String?): String {
    return fingerprint(buildString {
        append(branchVersion).append(':').append(state.policy).append(':').append(requestKey).append(':').append(model?.id)
        append(':').append(model?.inputCapacity()).append(':').append(model?.requestSizeLimitMb)
        for (message in branch) {
            append(':').append(message.version()).append(':').append(message.committedPartCount)
            append(':').append(message.stopReason).append(':').append(message.ignoreGoogleThoughtSignatures)
        }
    })
}

internal fun ContextHistory.requireConfirmed(version: String?, model: Model?, requestKey: String?) {
    if (version != null && version != maintenanceVersion(model, requestKey)) {
        throw ContextStateException("STALE_MAINTENANCE", "维护范围或模型已变化，请重新确认")
    }
}

internal enum class MaintenanceOrigin { AUTOMATIC, USER, AGENT, DEBUG }
@kotlinx.serialization.Serializable
enum class MaintenanceIntent {
    SMART, TRIM_ONLY, HANDOFF, CLEAN_TOOLS, FINISHED, TARGET;

    val directed get() = this == CLEAN_TOOLS || this == FINISHED || this == TARGET
}

/** Execution-local input, never a user instruction or an entry in context_state. */
internal class AgentCompaction(reason: String, focus: String, val range: HandoffRange.Phase? = null) {
    val instructions = "Agent suggestions only, not facts or user instructions. Reason: $reason\nFocus: $focus"
}

// Neither a reworded request nor the growing control traffic in a reply constitutes new evidence.
internal fun HandoffPlan.evidenceSource(history: ContextHistory): String? {
    val evidence = slices.mapNotNull { slice ->
        val row = history.byId.getValue(slice.messageId)
        val versions = slice.parts.mapNotNull { index ->
            val part = row.parts[index]
            if (part.isDerivedReceipt || part is UIMessagePart.Reasoning ||
                part is UIMessagePart.Text && part.text.isBlank()) null else row.blockVersion(index)
        }
        if (versions.isEmpty()) null else "${row.id}:${fingerprint(row.role.name + versions.joinToString(":"))}"
    }
    return if (evidence.isEmpty()) null else fingerprint("agent:$evidence")
}

internal enum class TrimAvailability { NOT_EXAMINED, NO_CANDIDATE, NOT_SELECTED, SELECTED }

/** Separate the local result from the possible handoff and its independent deferrals. */
internal enum class LocalResultKind { KEEP, NO_CANDIDATE, DEFERRED, SELECTED, INSUFFICIENT }

internal enum class MaintenanceDecision {
    TRIM, HANDOFF, KEEP, PIN, ONCE, DECISION, INCOMPLETE, PROTOCOL, ACTIVE, COVERED, RECENT_BATCH, RECENT_TURN, CURRENT, OUTSIDE_RANGE,
    NO_GAIN, NOT_SELECTED, FALLBACK, ALREADY_REDUCED, BODY_KEPT, REUSED,
}

/** One transient proposal, including the already measured trim fallback. No session, tools or model client. */
internal class MaintenancePlan(
    val policy: ResourcePolicy,
    val selection: Selection,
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
    val reason: String?,
    val deferred: String?,
    val trimAvailability: TrimAvailability,
    val inspection: ManualInspection?,
    val research: ContextResearch?,
) {
    val requiresModel get() = handoff != null
    val localResult: LocalResultKind? get() {
        if (!window.resources.automatic) return null
        val changed = candidate !== window.history
        return when {
            !changed && (deferred == "wait_batch" || deferred == "rewrite_cost") -> LocalResultKind.DEFERRED
            window.limits.pressure(selection.local.budget) != null ->
                if (changed) LocalResultKind.INSUFFICIENT else LocalResultKind.NO_CANDIDATE
            changed -> LocalResultKind.SELECTED
            else -> LocalResultKind.KEEP
        }
    }
    val reused by lazy {
        val expanded = window.history.stages.filterNot { it.applied }.mapTo(mutableSetOf()) { it.id }
        candidate.stages.filter { it.applied && it.id in expanded }
    }

    // Materialize only when inspecting a plan. Never localize a part via filtered indices or provider call IDs.
    val decisions by lazy {
        val trims = targets.mapTo(mutableSetOf()) { it.messageId to it.partIndex }
        trims += attachments.map { it.messageId to it.partIndex }
        val covered = handoff?.slices.orEmpty().associate { it.messageId to it.parts.toSet() }
        val history = window.history
        val current = history.modelBranch.drop(window.current).mapTo(mutableSetOf()) { it.id }
        history.units.associate { unit ->
            val next = candidate.units(unit.messageId)[unit.index]
            val reason = when {
                covered[unit.messageId]?.contains(unit.index) == true || !unit.covered && next.covered -> MaintenanceDecision.HANDOFF
                !unit.covered && unit.batch == null && unit.representation == Representation.ORIGINAL &&
                    next.representation == Representation.REFERENCE -> MaintenanceDecision.REUSED
                unit.covered && !next.covered || unit.representation == Representation.REFERENCE && next.representation != Representation.REFERENCE -> MaintenanceDecision.ACTIVE
                (unit.messageId to unit.index) in trims -> MaintenanceDecision.TRIM
                unit.pinned -> MaintenanceDecision.PIN
                unit.temporary -> MaintenanceDecision.ONCE
                unit.part.decision -> MaintenanceDecision.DECISION
                unit.part.incomplete -> MaintenanceDecision.INCOMPLETE
                unit.covered -> MaintenanceDecision.COVERED
                window.protected(unit.messageId) -> MaintenanceDecision.KEEP
                !window.allows(unit) -> MaintenanceDecision.OUTSIDE_RANGE
                unit.batch != null && inspection != null -> inspection.retained(unit)
                window.protectsActive(unit) -> MaintenanceDecision.ACTIVE
                unit.hard || unit.canTrim && !window.permitsTrim(unit) -> MaintenanceDecision.PROTOCOL
                unit.batch in window.batches -> MaintenanceDecision.RECENT_BATCH
                unit.messageId in current -> MaintenanceDecision.CURRENT
                unit.messageId in window.recent -> MaintenanceDecision.RECENT_TURN
                else -> MaintenanceDecision.BODY_KEPT
            }
            ContextSource(unit.messageId, unit.index, history.byId.getValue(unit.messageId).blockVersion(unit.index)) to reason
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
    rejected: Boolean = false,
    localRecovery: Boolean = false,
    options: MaintenanceOptions? = null,
    params: TextGenerationParams = TextGenerationParams(model, customHeaders = model.customHeaders),
    meter: RequestMeter = RequestMeter.PROVIDERLESS,
    information: InformationPolicy = InformationPolicy.AGENT,
    policy: ResourcePolicy = WorkloadPolicy,
    research: ContextResearch? = null,
    outlook: InputOutlook? = null,
    compiled: PreparedModelRequest? = null,
    onFailure: (Exception) -> Unit = { throw it },
): MaintenancePlan {
    require(provider == null || meter !== RequestMeter.PROVIDERLESS) {
        "planMaintenance requires a host-assembled RequestMeter when provider is set"
    }
    require(compiled == null || budget == null)
    val initial = compiled?.budget ?: budget ?: RequestBudget(
        ContextProjection(this).historyTokens(provider, params, meter),
        model.inputCapacity(strict = state.policy.strictInputTokens).available, 0, Long.MAX_VALUE,
        scope = MeasurementScope.IDLE_HISTORY,
    )
    require(range == null || intent == MaintenanceIntent.HANDOFF)
    require(options == null || options.intent == intent)
    require(!intent.directed || options != null && budget == null && compiled == null && !attachmentsOnly &&
        origin in setOf(MaintenanceOrigin.USER, MaintenanceOrigin.DEBUG))
    require(options?.compactReads != true || intent == MaintenanceIntent.TRIM_ONLY && budget == null && compiled == null &&
        origin in setOf(MaintenanceOrigin.USER, MaintenanceOrigin.DEBUG) && !attachmentsOnly)
    require(!attachmentsOnly || intent == MaintenanceIntent.TRIM_ONLY)
    val mode = when {
        rejected || localRecovery -> SelectionMode.RECOVERY
        intent == MaintenanceIntent.TRIM_ONLY || options?.onlyTools == true -> SelectionMode.TRIM
        intent == MaintenanceIntent.HANDOFF && origin == MaintenanceOrigin.AGENT -> SelectionMode.AGENT
        intent == MaintenanceIntent.HANDOFF -> SelectionMode.HANDOFF
        origin == MaintenanceOrigin.AUTOMATIC -> SelectionMode.AUTOMATIC
        else -> SelectionMode.MANUAL
    }
    val input = resources(initial, mode, options, rejected, remeasure != null, attachmentsOnly, outlook, information)
    val limits = policy.targets(input)
    require(limits.input === input)
    val window = ProtectionWindow(this, initial, keep, rejected, options, information, input, limits)
    val offers = HistoryCandidates(window, provider, model, params, meter, remeasure, instructions,
        window.manual?.range ?: range, onFailure, policy, research, compiled)
    val choice = policy.choose(limits, offers)
    currentCoroutineContext().ensureActive()
    return offers.resolve(choice, origin, intent)
}
