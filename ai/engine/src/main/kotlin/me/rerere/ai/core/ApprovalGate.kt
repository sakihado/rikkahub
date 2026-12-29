package me.rerere.ai.core

import kotlin.uuid.Uuid
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart

/** The local decision boundary. A hard rejection is a result, not a confirmation prompt. */
object ApprovalGate {
    sealed interface Requirement {
        data object Allow : Requirement
        data object Confirm : Requirement
        data object Answer : Requirement
        data class Reject(
            val reason: String, val output: List<UIMessagePart>? = null, val invalidInput: Boolean = false,
        ) : Requirement
    }

    enum class Interaction { CONFIRM, ANSWER, LOCAL_PROPOSAL }
    enum class Source { GENERIC, DIAGNOSTIC_CARD, DIAGNOSTIC_LEASE }

    /** GENERIC serves both chat and Web. Dedicated callers must still validate their card or lease. */
    fun acceptsDecision(
        call: UIMessagePart.Tool,
        interaction: Interaction,
        source: Source,
        decision: ToolApprovalState,
    ): Boolean {
        if (!call.isPending) return false
        return when (interaction) {
            Interaction.CONFIRM -> source == Source.GENERIC &&
                (decision == ToolApprovalState.Approved || decision is ToolApprovalState.Denied)
            Interaction.ANSWER -> source == Source.GENERIC &&
                (decision is ToolApprovalState.Answered || decision is ToolApprovalState.Denied)
            Interaction.LOCAL_PROPOSAL -> source != Source.GENERIC && !call.outcomeUnknown && !call.isInterrupted &&
                (decision is ToolApprovalState.Answered || decision is ToolApprovalState.Denied)
        }
    }

    // One identity per decision, not per provider call or execution target. Keep an open
    // card (including a legacy card) on re-entry, rotate after a consumed decision.
    internal fun awaitDecision(call: UIMessagePart.Tool): UIMessagePart.Tool =
        if (call.isPending) call else call.copy(
            approvalState = ToolApprovalState.Pending,
            interactionId = Uuid.random().toString(),
        )

    internal data class LocalCall(
        val call: UIMessagePart.Tool,
        val definition: Tool? = null,
        val rejection: Requirement.Reject? = null,
    )

    internal fun planLocal(call: UIMessagePart.Tool, lookup: (String) -> Tool?): LocalCall? {
        // Ownership is checked BEFORE name lookup, approval callbacks, or outcomeUnknown handling.
        if (!call.needsLocalHandling) return null
        val state = call.approvalState
        if (!call.outcomeUnknown && (state is ToolApprovalState.Denied || state is ToolApprovalState.Answered)) {
            return LocalCall(call)
        }
        val definition = lookup(call.toolName)
        if (definition != null && definition.executionScope != call.executionScope) {
            val reason = "Tool authorization changed. Request the tool again."
            return LocalCall(call.copy(approvalState = ToolApprovalState.Denied(reason)), rejection = Requirement.Reject(reason))
        }
        val args = call.inputAsJson()
        val policy = definition?.approvalPolicy?.invoke(args)
            ?: if (state == ToolApprovalState.Auto && definition?.needsApproval?.invoke(args) == true) {
                Requirement.Confirm
            } else Requirement.Allow
        val requirement = if (policy == Requirement.Answer && state == ToolApprovalState.Approved && !call.outcomeUnknown) {
            Requirement.Reject("This tool requires an answer, not a generic approval.")
        } else policy
        if (requirement is Requirement.Reject) {
            return LocalCall(call.copy(approvalState = ToolApprovalState.Denied(requirement.reason)), rejection = requirement)
        }
        val pending = call.outcomeUnknown || state == ToolApprovalState.Auto && requirement != Requirement.Allow
        return LocalCall(if (pending) awaitDecision(call) else call, definition)
    }
}
