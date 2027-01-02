package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.agent.StepRequest
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.MaintenanceRecord

data class PreparedContext(
    val request: StepRequest,
    val budget: RequestBudget,
    val state: ConversationContext,
    val record: MaintenanceRecord? = null,
    val baseline: RequestBudget = budget,
    val deferred: String? = null,
)

/** Only the final selected request earns a dispatch budget. A rejected attempt retains its
 * original baseline, not the new estimate. No observation is consumed by an individual result. */
class MainPreparation(private val meter: RequestMeter, private val strict: () -> Int?) {
    class Selected(val scope: SampleScope, val baseline: RequestBudget, val budget: RequestBudget, val time: Long)
    private var selected: Selected? = null
    private var visibility: ConversationContext? = null
    var receipt: String? = null
        private set

    fun validate(live: ConversationContext) {
        val scope = checkNotNull(visibility)
        check(live.excludedMessages == scope.excludedMessages && live.omitted == scope.omitted &&
            live.ignoreSignatures == scope.ignoreSignatures) { "History visibility changed before dispatch" }
        verify(checkNotNull(selected).budget)
    }

    fun verify(budget: RequestBudget) = budget.requireDispatch(meter.files, strict())

    fun recovered(rejected: StepRequest, state: ConversationContext, next: PreparedContext): Boolean =
        next.state != state && next.request.messages != rejected.messages &&
            next.budget.localTokens < checkNotNull(selected).budget.localTokens

    fun accept(
        prepared: PreparedContext, result: ConversationContext, scope: SampleScope, outlook: InputOutlook,
        retry: Boolean, agent: Boolean, now: Long,
    ): RequestBudget {
        val baseline = selected?.baseline?.takeIf { retry } ?: prepared.baseline
        val comparison = outlook.compare(baseline, prepared.budget).copy(deferred = prepared.deferred)
        val budget = prepared.budget.copy(comparison = comparison)
        selected = Selected(scope, baseline, budget, now)
        visibility = result
        receipt = when {
            !agent -> null
            !result.policy.enabled -> "disabled"
            !result.policy.canHandoff -> "local_only"
            else -> prepared.record?.result
        }
        return budget
    }

    fun adopted(): Selected? = selected.also { selected = null; visibility = null }
}
