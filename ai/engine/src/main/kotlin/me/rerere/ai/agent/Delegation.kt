package me.rerere.ai.agent

import me.rerere.ai.core.ApprovalGate
import me.rerere.ai.core.ApprovalGate.LocalCall
import me.rerere.ai.core.ApprovalGate.Requirement
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.HistoryCandidate
import java.security.MessageDigest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid

/** Only a trusted local tool can opt in. [scope] is an opaque binding, never a prompt or credential. */
data class DelegationPolicy(
    val scope: String,
    val maxStartsPerReply: Int,
    val modelLabel: String? = null,
    val workspaceRef: String? = null,
) {
    init {
        require(scope.isNotBlank() && maxStartsPerReply > 0)
    }

    // Bind a decision to the exact invocation, not just to a tool name or an endpoint.
    internal fun binding(parent: Uuid, call: UIMessagePart.Tool): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (field in listOf(scope, parent.toString(), call.toolName, call.toolCallId, call.input)) {
            val bytes = field.toByteArray()
            digest.update("${bytes.size}:".toByteArray())
            digest.update(bytes)
        }
        return digest.digest().toHexString()
    }
}

/** Available only inside a durably started delegate. Propagates to children to forbid recursion. */
class DelegatedRun internal constructor(val parentId: Uuid, val runId: Uuid) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DelegatedRun>
}

/** Reconstructed from the active reply after every approval; reservations do not persist until start. */
internal class DelegationBudget private constructor(private val parent: Uuid, private var starts: Long, private val nested: Boolean) {
    constructor(message: UIMessage, nested: Boolean) : this(message.id,
        message.parts.filterIsInstance<UIMessagePart.Tool>().sumOf { it.delegation?.starts?.coerceAtLeast(0)?.toLong() ?: 0L }, nested)

    constructor(answer: HistoryCandidate, nested: Boolean) : this(answer.id,
        answer.calls.values.count { it.dispatch?.delegateRun != null }.toLong(), nested)

    fun check(plan: LocalCall): LocalCall {
        val call = plan.call
        val policy = plan.definition?.delegation
        val stamp = call.delegation
        if (plan.rejection != null || policy == null && stamp == null ||
            call.approvalState is ToolApprovalState.Denied || call.approvalState is ToolApprovalState.Answered) return plan
        val reason = when {
            nested -> "Nested delegation is not allowed."
            policy == null || policy.binding(parent, call) != stamp?.scope -> "Delegation scope changed; request a new task."
            starts >= policy.maxStartsPerReply -> "Delegation budget exhausted for this reply."
            else -> {
                starts++
                return if (call.approvalState == ToolApprovalState.Auto) {
                    plan.copy(call = ApprovalGate.awaitDecision(call))
                } else plan
            }
        }
        return plan.copy(rejection = Requirement.Reject(reason))
    }
}
