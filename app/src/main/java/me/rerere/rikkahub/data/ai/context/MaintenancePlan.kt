package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.AttachmentSize
import me.rerere.ai.util.HistoryTrimStats
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.rikkahub.data.ai.UnmeasuredAttachment
import me.rerere.rikkahub.data.ai.tools.isSessionTool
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
enum class MaintenanceIntent { SMART, TRIM_ONLY, HANDOFF }

/** Execution-local input, never a user instruction or an entry in context_state. */
internal class AgentCompaction(reason: String, focus: String, val range: HandoffRange.Phase? = null) {
    val instructions = "Agent suggestions only, not facts or user instructions. Reason: $reason\nFocus: $focus"
}

// Neither a reworded request nor the growing control traffic in a reply constitutes new evidence.
private fun HandoffPlan.agentSource(): String? {
    val evidence = projection.messages.drop(if (batch == null) 0 else 1).mapNotNull { message ->
        val parts = message.parts.filterNot { part ->
            part is UIMessagePart.Tool && (part.isSessionTool || part.toolName == "conversation_history") ||
                part is UIMessagePart.Reasoning || part is UIMessagePart.Text && part.text.isBlank()
        }
        if (parts.isEmpty()) null else "${message.id}:${message.copy(parts = parts).version()}"
    }
    return if (evidence.isEmpty()) null else fingerprint("agent:$evidence")
}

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
    val reason: String?,
    val deferred: String?,
) {
    val requiresModel get() = handoff != null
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
                unit.covered && !next.covered || unit.representation == Representation.REFERENCE && next.canTrim -> MaintenanceDecision.ACTIVE
                (unit.messageId to unit.index) in trims -> MaintenanceDecision.TRIM
                unit.pinned -> MaintenanceDecision.PIN
                unit.temporary -> MaintenanceDecision.ONCE
                unit.part.decision -> MaintenanceDecision.DECISION
                unit.part.incomplete -> MaintenanceDecision.INCOMPLETE
                unit.covered -> MaintenanceDecision.COVERED
                window.protected(unit.messageId) -> MaintenanceDecision.KEEP
                !window.allows(unit) -> MaintenanceDecision.OUTSIDE_RANGE
                window.protectsActive(unit) -> MaintenanceDecision.ACTIVE
                unit.hard || unit.canTrim && !window.permitsTrim(unit) -> MaintenanceDecision.PROTOCOL
                unit.batch in window.batches -> MaintenanceDecision.RECENT_BATCH
                unit.messageId in current -> MaintenanceDecision.CURRENT
                unit.messageId in window.recent -> MaintenanceDecision.RECENT_TURN
                else -> MaintenanceDecision.OUTSIDE_RANGE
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
    onFailure: (Exception) -> Unit = { throw it },
): MaintenancePlan {
    require(provider == null || meter !== RequestMeter.PROVIDERLESS) {
        "planMaintenance requires a host-assembled RequestMeter when provider is set"
    }
    val initial = budget ?: RequestBudget(
        ContextProjection(this).historyTokens(provider, params, meter),
        model.inputCapacity(strict = state.policy.strictInputTokens).available, 0, Long.MAX_VALUE,
        scope = MeasurementScope.IDLE_HISTORY,
    )
    // Idle planning cannot certify a compiled prefix or revive a stale provider observation.
    val window = ProtectionWindow(this, initial, keep, rejected, options)
    val smart = intent == MaintenanceIntent.SMART
    val goal = window.requested != null
    // An explicit size/release target is a request, not a prediction. Idle history alone
    // cannot prove that a compiled request would overflow, even at the local limit.
    fun urgent(now: RequestBudget) = budget != null && window.urgent(now)
    fun unverified(now: RequestBudget): Boolean {
        if (!smart || goal || urgent(now)) return false
        if (now.reportedBase == null) return true
        return now.restored && window.pressure(now.copy(inputTokens = now.localTokens)) != window.pressure(now)
    }
    val pressure = window.pressure(initial)
    val redundancyOnly = unverified(initial)
    var deferred: String? = if (redundancyOnly && (pressure != null ||
        window.pressure(initial.copy(inputTokens = initial.localTokens)) != null)) "unverified_input" else null
    var reason = pressure.takeUnless { redundancyOnly }
    require(range == null || intent == MaintenanceIntent.HANDOFF)
    require(!attachmentsOnly || intent == MaintenanceIntent.TRIM_ONLY)
    val selection = window.manual?.range ?: range
    var attachments = emptyList<AttachmentSize>()
    val stats = if (attachmentsOnly || intent == MaintenanceIntent.HANDOFF ||
        smart && units.none { it.canTrim && (reason != null || !window.soft(it.batch)) }) {
        HistoryTrimStats.Empty
    } else trimStats(provider, params = params, meter = meter)
    val groups = ContextPlanner.trim(window, trimCandidates(stats))
    val targets = mutableListOf<TrimmableStepSize>()
    var candidate = this
    var measured: PreparedModelRequest? = null
    var current = initial
    fun unit(step: TrimmableStepSize) = units(step.messageId)[step.partIndex]
    suspend fun trim(soft: Boolean) {
        val spare = smart && !goal && reason == null
        val all = !smart && !goal || spare
        val eligible = groups.filter { group ->
            if (group.sumOf { it.savedTokens } <= 0 && current.bodyBytes <= current.bodyLimit && smart) return@filter false
            val key = unit(group.first()).batch
            window.soft(key) == soft && (!soft || key != window.latest)
        }
        val remaining = (if (spare) window.localBatch(eligible) else eligible).iterator()
        val target = if (soft) window.emergencyTarget else window.target
        while (remaining.hasNext() && (all || current.inputTokens > target || !goal && !current.fits)) {
            val selected = mutableListOf<TrimmableStepSize>()
            var tokens = current.inputTokens.toLong() - target
            var bytes = (current.bodyBytes - current.bodyLimit).coerceAtLeast(0)
            do {
                for (step in remaining.next()) {
                    tokens -= step.savedTokens
                    bytes -= step.savedBytes
                    selected += step
                }
            } while (remaining.hasNext() && (all || tokens > 0 || bytes > 0))
            if (selected.isEmpty()) break
            if (smart && !goal && !urgent(current) && !window.worthwhile(selected.sumOf { it.savedTokens })) break
            // Ownership follows intent, not whether the trigger came from a debug or UI surface.
            val next = candidate.trimmed(selected, manual = options != null || intent == MaintenanceIntent.TRIM_ONLY)
            val tested = try {
                if (smart) remeasure?.invoke(next) else null
            } catch (_: UnmeasuredAttachment) {
                break // Never fall back to arithmetic savings for an unmeasured alternative.
            }
            if (tested != null && !tested.budget.improves(current)) break
            val evaluated = tested?.budget ?: if (smart && budget == null) {
                initial.copy(inputTokens = ContextProjection(next).historyTokens(provider, params, meter))
            } else null
            val gain = evaluated?.let { current.localTokens.toLong() - it.localTokens }
            if (gain != null && !goal && !urgent(current) && !window.worthwhile(gain)) break
            if (spare) {
                if (gain != null && !window.usefulBatch(gain)) break
                reason = "redundancy"
            }
            current = evaluated ?: current.copy(
                inputTokens = (tokens + target).coerceAtLeast(0).toInt(),
                bodyBytes = (current.bodyBytes - selected.sumOf { it.savedBytes }).coerceAtLeast(0),
            )
            measured = tested
            targets += selected
            candidate = next
            if ((soft && current.fits) || unverified(current)) break
        }
    }
    if (intent != MaintenanceIntent.HANDOFF) trim(false)
    if (attachmentsOnly || options?.includeAttachments == true &&
        (intent == MaintenanceIntent.HANDOFF || !smart && !goal || !unverified(current) && window.pressure(current) != null)) {
        val available = window.attachmentTargets(provider, model, meter)
        var need = current.inputTokens.toLong() - window.target
        attachments = available.takeWhile { item ->
            val select = !goal || intent == MaintenanceIntent.HANDOFF || need > 0L
            need -= units(item.messageId)[item.partIndex].tokens
            select
        }
        candidate = candidate.omitting(attachments)
    }
    // No OCR, model calls or remote reads for idle estimates. Rebuild the actual local view,
    // including references and attachment markers, before deciding whether a handoff is still needed.
    if (budget == null && (attachments.isNotEmpty() || !smart && candidate !== this)) {
        current = initial.copy(inputTokens = ContextProjection(candidate).historyTokens(provider, params, meter))
    }

    // An existing stage is a local option, not another compression request. Rebuild and measure
    // it just like a trim. Only give up active material when the request would otherwise be blocked.
    var relaxed = false
    if (smart && !unverified(current) && window.pressure(current) != null &&
        (remeasure != null || options != null) && stages.any { !it.applied }) {
        for (borrow in listOf(false, true)) {
            if (borrow && (options != null || !urgent(current))) break
            val reused = candidate.reuseStages(window, relax = borrow)
            if (reused === candidate) continue
            val tested = try {
                remeasure?.invoke(reused)
            } catch (_: UnmeasuredAttachment) {
                break
            }
            val next = tested?.budget ?: initial.copy(inputTokens = ContextProjection(reused).historyTokens(provider, params, meter))
            val gain = current.localTokens.toLong() - next.localTokens
            if (!next.improves(current) || !goal && !urgent(current) && !window.worthwhile(gain)) break
            candidate = reused
            current = next
            measured = tested
            relaxed = borrow
        }
    }
    var attempted: String? = null
    var skipReason: String? = null
    var handoff: HandoffPlan? = null
    if (intent == MaintenanceIntent.HANDOFF) {
        handoff = try {
            candidate.handoffPlan(window, explicit = true, budget = HandoffBudget(
                model, provider, current.takeIf { goal }, window.target, state.policy.strictInputTokens, params, meter,
            ), instructions = instructions, range = selection)
        } catch (error: ContextStateException) {
            if (!error.budgetExceeded || (origin != MaintenanceOrigin.AGENT && options == null)) throw error
            skipReason = "handoff_budget"
            null
        }
        if (origin == MaintenanceOrigin.AGENT) {
            reason = "agent"
            attempted = handoff?.agentSource()
            skipReason = when {
                attempted == null -> skipReason ?: "no_safe_range"
                attempted == state.lastUnproductiveSource -> "same_source"
                else -> null
            }
            if (skipReason != null) handoff = null
        }
    } else if (smart && localRecovery) {
        // An already processed handoff must not mask local recovery by proposing a second one.
        if (urgent(current)) {
            relaxed = true
            trim(true)
        }
    } else if (unverified(current) && (window.pressure(current) != null || work.phaseEnd != null)) {
        deferred = "unverified_input"
    } else if (smart && (window.pressure(current) != null || !goal && work.phaseEnd != null)) {
        try {
            fun capacity() = HandoffBudget(model, provider, current,
                if (relaxed && urgent(current)) window.emergencyTarget else window.target, state.policy.strictInputTokens, params, meter)
            val normal = capacity()
            val closed = if (window.pressure(current) == null) {
                work.phaseEnd?.let { HandoffRange.Phase(it.branch.last()) }
            } else null
            if (closed != null && reason == null) reason = "closed_phase"
            handoff = candidate.handoffPlan(window, budget = normal, instructions = instructions, range = selection ?: closed)
            if (options == null && urgent(current) && (handoff == null || !normal.canRelieveLimits(handoff, current))) {
                relaxed = true
                trim(true)
                // A hard limit may borrow soft protection, but restore it as soon as the trim suffices.
                handoff = if (!unverified(current) && window.pressure(current) != null) {
                    candidate.handoffPlan(window, relax = urgent(current), budget = capacity(), instructions = instructions)
                } else null
            }
            if (options == null && handoff != null && !current.fits && !capacity().canRelieveLimits(handoff, current)) handoff = null
            if (handoff != null && !urgent(current)) {
                val gain = handoff.estimatedNetTokens
                val cost = handoff.inputTokens.toLong() + normal.reserve
                if (gain <= 0 || !window.worthwhile(gain, cost)) {
                    deferred = "not_worthwhile"
                    handoff = null
                }
            }
            if (handoff != null) {
                if (closed != null) reason = "closed_phase"
                attempted = fingerprint(handoff.projection.messages.joinToString { "${it.id}:${it.version()}" } +
                    model.id + ":" + window.high + instructions)
                if (!urgent(current) && state.lastUnproductiveSource == attempted) {
                    skipReason = "same_source"
                    handoff = null
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (options == null && !current.canSendChat) throw error
            handoff = null
            skipReason = "handoff_failed"
            onFailure(error)
        }
    }
    if (smart && !rejected && !relaxed && handoff == null && remeasure != null && initial.fits &&
        current.fits && !window.tight(current)) {
        val restored = candidate.restoreActive(window, window.remaining(current))
        if (restored !== candidate) {
            val tested = try {
                remeasure(restored)
            } catch (_: UnmeasuredAttachment) {
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onFailure(error)
                null
            }
            if (tested != null && tested.budget.fits && !window.tight(tested.budget)) {
                candidate = restored
                current = tested.budget
                measured = tested
                reason = "active_evidence"
            }
        }
    }
    currentCoroutineContext().ensureActive()
    if (intent == MaintenanceIntent.HANDOFF && handoff == null) {
        // Attachment omission is never a substitute for the requested summary.
        candidate = this
        current = initial
        attachments = emptyList()
    }
    if (options != null) {
        if (handoff == null && candidate === this && skipReason == null) {
            skipReason = deferred ?: if ((smart || goal) && reason == null) "sufficient" else "no_safe_range"
        }
        if (!smart) reason = if (goal) "goal" else "manual"
    }
    val saved = initial.localTokens.toLong() - current.localTokens
    return MaintenancePlan(origin, intent, window, stats, targets, candidate, measured, handoff,
        saved + (handoff?.estimatedNetTokens ?: 0L), groups.size, current.localTokens, relaxed, attempted, skipReason, attachments, reason, deferred)
}
