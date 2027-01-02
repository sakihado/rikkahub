package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.util.HistoryTrimStats
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.rikkahub.data.ai.tools.CONVERSATION_HISTORY
import me.rerere.rikkahub.data.ai.tools.SESSION_STATE
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.MaintenanceRecord
import me.rerere.rikkahub.data.model.withRecord

internal data class PreparedContext(
    val request: StepRequest,
    val budget: RequestBudget,
    val state: ConversationContext,
    val record: MaintenanceRecord? = null,
    val baseline: RequestBudget = budget,
    val deferred: String? = null,
)

internal typealias ContextTrace = (String, Int) -> Unit
internal fun elapsed(start: Long) = (System.nanoTime() - start) / 1_000_000L

/** No session writes while planning. Only a successfully measured candidate can be committed. */
internal class ContextManager(
    private val provider: ProviderSetting?,
    private val trace: ContextTrace = { _, _ -> },
    private val manualModel: Model = Model(),
    private val validate: (ContextHistory) -> Unit = {},
    private val manualParams: TextGenerationParams = TextGenerationParams(manualModel, customHeaders = manualModel.customHeaders),
    private val meter: RequestMeter = RequestMeter.PROVIDERLESS,
    private val information: InformationPolicy = InformationPolicy.AGENT,
    private val policy: ResourcePolicy = WorkloadPolicy,
    private val handoff: suspend (ContextProjection, String) -> String,
) {
    init {
        require(provider == null || meter !== RequestMeter.PROVIDERLESS) {
            "ContextManager requires a host-assembled RequestMeter when provider is set"
        }
    }

    private suspend fun summarize(maintenance: MaintenancePlan): ContextHistory {
        val history = maintenance.candidate
        val plan = checkNotNull(maintenance.handoff)
        val automatic = maintenance.origin == MaintenanceOrigin.AUTOMATIC
        val start = System.nanoTime()
        trace("handoff_messages", plan.slices.size)
        trace("handoff_tools", plan.slices.sumOf { slice -> slice.parts.count { history.units(slice.messageId)[it].batch != null } })
        currentCoroutineContext().ensureActive()
        val result = try {
            handoff(plan.projection, plan.instructions)
        } finally {
            trace("handoff_ms", elapsed(start).toInt())
        }
        return history.compacted(plan.count, result, plan.batch, plan.slices, automatic, plan.inputTokens, elapsed(start), plan.offset, plan.retained)
    }

    // An indexed stage can be cheap *today* even if it expands to more than it replaced.
    // Test just that competing focus, without mutating the question or switching branches.
    private fun ContextHistory.hiddenNewStage() = state.checkpoints.lastOrNull()?.id?.takeIf {
        stages.size > 1 && it != relevantStage(stages.filter { stage -> stage.applied })?.id
    }

    suspend fun compact(
        history: ContextHistory,
        keep: Int,
        instructions: String,
        origin: MaintenanceOrigin = MaintenanceOrigin.USER,
        range: HandoffRange? = null,
    ): ContextHistory {
        val start = System.nanoTime()
        val plan = history.planMaintenance(origin, MaintenanceIntent.HANDOFF, provider, keep, instructions, manualModel, range = range, params = manualParams, meter = meter, information = information, policy = policy)
        return applyManual(plan, start)
    }

    /** Local and paid operations publish a single, remeasured result. An explicit handoff is not a trim fallback. */
    suspend fun applyManual(plan: MaintenancePlan, start: Long): ContextHistory {
        val window = plan.window
        val history = window.history
        if (!plan.requiresModel && plan.intent == MaintenanceIntent.HANDOFF) {
            throw ContextStateException("NO_COMPACTABLE_HISTORY", "没有可安全交接的完整历史，检查保护项与保留范围")
        }
        validate(history)
        if (!plan.requiresModel && plan.candidate === history) return history
        val before = window.before
        var result = if (plan.requiresModel) summarize(plan) else plan.candidate
        currentCoroutineContext().ensureActive()
        validate(history)
        var after = if (plan.requiresModel) ContextProjection(result).historyTokens(provider, manualParams, meter) else plan.afterTrim
        val local = plan.selection.local.budget
        val noGain = plan.requiresModel && run {
            val expanded = result.hiddenNewStage()?.let {
                ContextProjection(result, expand = it).historyTokens(provider, manualParams, meter)
            } ?: after
            !plan.policy.acceptGenerated(window.resources.mode, local, local.copy(inputTokens = maxOf(after, expanded)))
        }
        if (plan.requiresModel) plan.research?.record { ResearchEvent.Review(plan.afterTrim, after, !noGain) }
        if (noGain && plan.intent == MaintenanceIntent.HANDOFF) {
            throw ContextStateException("INSUFFICIENT_GAIN", "交接后历史没有缩小，未替换原文")
        }
        if (noGain) {
            result = plan.candidate
            after = plan.afterTrim
        }
        val options = window.manual?.options
        val record = MaintenanceRecord(
            time = System.currentTimeMillis(),
            reason = plan.reason ?: "manual",
            result = when {
                noGain -> "insufficient_gain"
                plan.requiresModel -> "handoff"
                plan.reused.isNotEmpty() || result.state.decisionReferences != history.state.decisionReferences -> "reused"
                else -> "trimmed"
            },
            before = before,
            after = after,
            target = if (plan.intent == MaintenanceIntent.SMART || window.requested != null) window.target else before,
            recentTokens = window.recentTokens,
            protectedCount = history.units.count { it.pinned || it.temporary || window.protected(it.messageId) },
            batches = window.batches.count { window.soft(it) },
            trimmed = plan.targets.size,
            elapsedMs = elapsed(start),
            afterTrim = plan.afterTrim,
            candidateGroups = plan.candidateGroups,
            estimatedNetTokens = plan.estimatedNetTokens,
            attachments = plan.attachments.size,
            summaryCalls = if (plan.requiresModel) 1 else 0,
            attemptedSource = plan.selection.handoff?.source,
            manualIntent = plan.intent.name,
            indexed = plan.targets.count { it.compact },
            folded = plan.targets.count { it.foldCall && !it.compact },
            shortfall = window.requested?.takeIf { options?.sizeGoal == true }?.let { (after.toLong() - it).coerceAtLeast(0) },
        )
        return result.copy(state = result.state.withRecord(record))
    }

    suspend fun prepare(
        history: ContextHistory,
        onFailure: (Exception) -> Unit,
        previous: InputObservation? = null,
        rejected: Boolean = false,
        agent: AgentCompaction? = null,
        outlook: InputOutlook? = null,
        retryReceipt: String? = null,
        chat: Conversation? = null,
        research: ContextResearch? = null,
        reserveHandoff: suspend (String) -> Unit = {},
        project: suspend (ContextProjection) -> PreparedModelRequest,
    ): PreparedContext {
        require(!rejected || agent == null)
        val start = System.nanoTime()
        val policy = history.state.policy
        suspend fun measure(
            value: ContextHistory, receipt: String? = retryReceipt, compiled: StepRequest? = null, expand: kotlin.uuid.Uuid? = null,
        ): PreparedModelRequest {
            val t = System.nanoTime()
            research?.projecting()
            val prepared = compiled?.measure(provider, trackPrefix = true, meter = meter)
                ?: project(ContextProjection(value, receipt, expand))
            val local = prepared.copy(budget = prepared.budget.forChat(policy.strictInputTokens, previous))
            val result = if (value === history && previous == null && chat != null && provider != null) {
                local.copy(budget = local.restoreUsage(history, chat, provider))
            } else local
            val ms = elapsed(t)
            research?.measured(ms)
            trace("projection_ms", ms.toInt())
            return result
        }
        val blocked = if (agent != null && !policy.canHandoff) {
            if (policy.enabled) "local_only" else "disabled"
        } else null
        val receipt = blocked ?: retryReceipt
        history.baselineResearch = research
        var request = try {
            measure(history, receipt)
        } finally {
            history.baselineResearch = null
        }
        history.reportDecisions(research)
        val initial = request.budget
        research?.record {
            val capacity = initial.capacity
            ResearchEvent.Baseline(initial.measurement(), initial.inputLimit, initial.chatSendLimit, initial.bodyLimit,
                capacity?.window, capacity?.source, capacity?.providerInputLimit, capacity?.outputReserve)
        }
        suspend fun remeasure(value: ContextHistory, receipt: String? = blocked ?: retryReceipt): PreparedModelRequest {
            val next = measure(value, receipt)
            return next.copy(budget = next.budget.forRewriteOf(initial))
        }
        trace("local_tokens", initial.localTokens)
        trace(initial.inputBasis, initial.ignoredInput ?: initial.reportedBase ?: 0)
        trace("initial_tokens", initial.inputTokens)
        trace("version", history.checkpoints.size)
        fun checkDispatch(budget: RequestBudget) {
            budget.requireChatFits()
            if (!budget.fits) trace("window_advisory", budget.inputLimit)
        }
        // The hint is not an input to maintenance. Try it only on the chosen projection, using
        // the very same compiler pass and dispatch limits; never free space to accommodate it.
        suspend fun finish(
            value: ContextHistory, record: MaintenanceRecord? = null, changes: List<MaterialChange> = emptyList(),
        ): PreparedContext {
            checkDispatch(request.budget)
            val high = minOf(initial.inputLimit, policy.triggerTokens.takeIf { it > 0 } ?: Int.MAX_VALUE)
            val tools = request.step.params.tools
            // Only a new result reference warrants a lookup hint. Progress reminders still need
            // room before maintenance; neither hint may trigger another cut or a retry.
            val lookup = !rejected && changes.isNotEmpty() && tools.any { it.name == CONVERSATION_HISTORY } &&
                history.introducesReferences(changes)
            val hints = when {
                rejected || request.beforeReplay.messages.isEmpty() -> emptyList()
                lookup -> listOf(HISTORY_HINT)
                initial.inputTokens < high && initial.bodyBytes < initial.bodyLimit &&
                    tools.any { it.name == SESSION_STATE } && history.facts.remindProgress ->
                    listOf(value.facts.progressHint(), PROGRESS_HINT).distinct()
                else -> emptyList()
            }
            // Fall back to the plain reminder if refs don't fit. Measure from the same
            // compiled input, never stack the two tails or re-run prompt tools.
            for (hint in hints) {
                try {
                    val hinted = measure(value, compiled = request.beforeReplay.withContextHint(hint))
                    val budget = hinted.budget.forRewriteOf(initial)
                    if (budget.fits && budget.canSendChat && budget.inputTokens <= high &&
                        (!lookup || budget.improves(initial))) {
                        request = hinted.copy(budget = budget)
                        break
                    }
                } catch (error: ContextStateException) {
                    if (!error.budgetExceeded) throw error
                }
            }
            return PreparedContext(request.step, request.budget, value.state, record, initial)
        }
        if (!policy.enabled) {
            validate(history)
            trace("disabled", initial.inputTokens)
            research?.record { ResearchEvent.Choice(null, SelectionOutcome.UNCHANGED, ResearchCode.DISABLED) }
            return finish(history)
        }
        val plan = if (agent == null || blocked != null) history.planMaintenance(
            MaintenanceOrigin.AUTOMATIC, MaintenanceIntent.SMART, provider,
            model = request.step.params.model, params = request.step.params, compiled = request, remeasure = { remeasure(it) }, rejected = rejected,
            localRecovery = retryReceipt != null, outlook = outlook, meter = meter, onFailure = onFailure,
            information = information, policy = this.policy, research = research,
        ) else history.planMaintenance(
            MaintenanceOrigin.AGENT, MaintenanceIntent.HANDOFF, provider, instructions = agent.instructions,
            model = request.step.params.model, params = request.step.params, compiled = request, range = agent.range, meter = meter, information = information, policy = this.policy, research = research,
        )
        validate(history)
        plan.deferred?.let { trace(it, initial.inputTokens) }
        if (plan.candidate === history && !plan.requiresModel && plan.skipReason == null) {
            trace(plan.reason ?: "append", initial.inputTokens)
            // Surface only a real no-op in the existing adopted-step window, not in storage.
            val deferred = plan.reason?.takeIf { it == "protected_floor" } ?: plan.deferred
            return finish(history).copy(deferred = deferred)
        }
        val window = plan.window
        val reason = plan.reason ?: plan.skipReason ?: "local"
        trace(reason, window.high)
        trace("target", window.target)
        trace("recent_tokens", window.recentTokens)
        trace("protected_batches", window.batches.size)
        val protected = history.units.count { it.pinned || it.temporary }
        trace("protected_units", protected)
        trace("candidate_groups", plan.candidateGroups)
        trace("after_trim", plan.afterTrim)
        if (plan.relaxed) trace("relax_soft_only", 1)
        request = checkNotNull(plan.measured)
        var candidate = plan.candidate
        var applied = plan
        var result = plan.skipReason ?: when {
            reason == "active_evidence" -> "restored"
            candidate.state.checkpoints != history.state.checkpoints ||
                candidate.state.decisionReferences != history.state.decisionReferences -> "reused"
            plan.targets.isNotEmpty() -> "trimmed"
            protected > 0 -> "protected"
            else -> "no_safe_range"
        }
        // A provider's input rejection may justify a smaller local view, not a second paid handoff.
        if (plan.requiresModel) {
            check(policy.canHandoff && !rejected)
            // A failed reservation is not a generation failure. Never call out on a stale binding.
            reserveHandoff(checkNotNull(plan.selection.handoff?.source))
            try {
                val compressed = summarize(plan)
                val next = remeasure(compressed, if (agent != null) "handoff" else null)
                val expanded = compressed.hiddenNewStage()?.let {
                    measure(compressed, if (agent != null) "handoff" else null, expand = it).budget.forRewriteOf(initial)
                }
                val accepted = plan.policy.reviewChat(window.resources, request.budget, next.budget) &&
                    (expanded == null || !request.budget.canSendChat || plan.policy.reviewChat(window.resources, request.budget, expanded))
                research?.record {
                    ResearchEvent.Review(request.budget.localTokens, next.budget.localTokens, accepted, expanded?.localTokens)
                }
                if (accepted) {
                    request = next
                    candidate = compressed
                    result = "handoff"
                } else result = if (agent != null && !next.budget.fits) "handoff_budget" else "insufficient_gain"
            } catch (cancelled: CancellationException) {
                trace("cancelled", 1)
                throw cancelled
            } catch (error: Exception) {
                if (agent == null && !request.budget.canSendChat) throw error
                result = if (agent != null && error is ContextStateException && error.budgetExceeded) {
                    "handoff_budget"
                } else "handoff_failed"
                onFailure(error)
            }
        }
        currentCoroutineContext().ensureActive()
        if (agent != null && blocked == null && result != "handoff") {
            request = remeasure(history, result)
            // The receipt itself counts. If normal continuation would be blocked, try the
            // ordinary local safety pass, not another paid summary or a false success receipt.
            if (!request.budget.canSendChat) {
                applied = history.planMaintenance(
                    MaintenanceOrigin.AUTOMATIC, MaintenanceIntent.SMART, provider,
                    model = request.step.params.model, params = request.step.params, compiled = request, localRecovery = true,
                    remeasure = { remeasure(it, result) }, meter = meter, onFailure = onFailure,
                    information = information, policy = this.policy, research = research,
                )
                request = checkNotNull(applied.measured)
                candidate = applied.candidate
            }
        }
        if (candidate !== history) candidate.reportDecisions(research, history)
        val trimmed = applied.targets.size
        trace("trimmed_results", trimmed)
        trace("net_tokens", initial.localTokens - request.budget.localTokens)
        trace(result, request.budget.inputTokens)
        val record = MaintenanceRecord(
            System.currentTimeMillis(), reason, result, initial.localTokens, request.budget.localTokens,
            window.target, window.recentTokens, protected, window.batches.size, trimmed, elapsed(start),
            applied.afterTrim, applied.candidateGroups, applied.relaxed, plan.attempted,
            estimatedNetTokens = applied.estimatedNetTokens,
            summaryCalls = if (plan.requiresModel) 1 else 0,
            folded = applied.targets.count { it.foldCall },
            decisionInput = initial.inputTokens, reportedBase = initial.reportedBase, inputBasis = initial.inputBasis,
        )
        // A new handoff already points to history.
        return finish(candidate, record, if (result == "handoff") emptyList() else applied.selection.local.changes)
    }
}

/** One lookup cue when an answer first gains references, not on every sliding-window cut.
 * Group v2 originals by answer just like a legacy aggregate. No persistent reminder flag. */
private fun ContextHistory.introducesReferences(changes: List<MaterialChange>): Boolean {
    val answers = changes.mapNotNullTo(mutableSetOf()) { (from, to) ->
        if (from.carriesResult && (to == Presentation.RESULT_REFERENCE || to == Presentation.SHORT_RECORD)) {
            byId.getValue(from.source.messageId).answerOrInput
        } else null
    }
    if (answers.isEmpty()) return false
    for (unit in units) {
        if (unit.representation != Representation.REFERENCE) continue
        answers.remove(byId.getValue(unit.messageId).answerOrInput)
        if (answers.isEmpty()) return false
    }
    return true
}

/** Inspect canonical, marked parts once. A partial handoff must not renumber the surviving tools. */
internal suspend fun ContextHistory.trimStats(
    provider: ProviderSetting?,
    single: Int? = null,
    params: TextGenerationParams? = null,
    meter: RequestMeter = RequestMeter.PROVIDERLESS,
    includeSmall: Boolean = false,
) = meter.inspectTrim(
    messages = active,
    includeSmall = includeSmall,
    original = ::trimOriginal,
    provider = provider,
    params = params,
    allowFold = { id, index -> limits[id]?.fold != false && units(id)[index].canTrim && (single == null || index == single) },
) { id, index ->
    val unit = units(id)[index]
    id !in indexedRows && limits[id]?.trim != false && !unit.covered && unit.part.recoverable
}.let { stats ->
    if (readIndexes.isEmpty()) stats else stats.copy(activeBytes = stats.activeBytes + readIndexes.sumOf { it.text.toByteArray().size.toLong() })
}

internal suspend fun ContextHistory.trimCandidates(
    provider: ProviderSetting?,
    meter: RequestMeter = RequestMeter.PROVIDERLESS,
) = trimCandidates(trimStats(provider, meter = meter))

internal fun ContextHistory.trimCandidates(stats: HistoryTrimStats): List<TrimmableStepSize> =
    stats.steps.filter { it.changes && facts.trimAllowed(units(it.messageId)[it.partIndex]) }

internal suspend fun ContextHistory.manualTrim(
    provider: ProviderSetting?,
    keep: Int,
    origin: MaintenanceOrigin = MaintenanceOrigin.USER,
    meter: RequestMeter = RequestMeter.PROVIDERLESS,
): ContextHistory = planMaintenance(origin, MaintenanceIntent.TRIM_ONLY, provider, keep, meter = meter).candidate

/** Only the display row uses active message indices; part indices are always canonical. */
internal suspend fun ContextHistory.trimPreview(
    provider: ProviderSetting?,
    keep: Int = 0,
    meter: RequestMeter = RequestMeter.PROVIDERLESS,
): HistoryTrimStats {
    val plan = planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, provider, keep, meter = meter)
    val positions = active.mapIndexed { index, message -> message.id to index }.toMap()
    val selected = plan.targets.mapTo(mutableSetOf()) { it.messageId to it.partIndex }
    val steps = plan.stats.steps.filter { it.trimmed && (it.messageId to it.partIndex) !in selected } + plan.targets
    return plan.stats.copy(steps = steps.map { it.copy(messageIndex = positions.getValue(it.messageId)) })
}
