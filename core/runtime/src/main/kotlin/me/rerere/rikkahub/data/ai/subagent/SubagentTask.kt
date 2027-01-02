package me.rerere.rikkahub.data.ai.subagent

import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.MAX_TOOL_OUTPUT_CHARS
import kotlin.uuid.Uuid

enum class TaskStatus {
    WAITING_APPROVAL, QUEUED, RUNNING, STOPPING, SETTLING, DENIED, INTERRUPTED, UNKNOWN,
    COMPLETED, FAILED, CANCELLED, BLOCKED, TIMEOUT, LIMITED, TRUNCATED, UNAVAILABLE,
}

/** A read-only projection. Use [result] for durable facts and [activity] only for optional detail. */
data class SubagentTask(
    val parentId: Uuid,
    val runId: Uuid?,
    val request: DelegateTask?,
    val status: TaskStatus,
    val result: SubagentResult? = null,
    val activity: RunActivity? = null,
    val modelLabel: String? = null,
    val workspaceRef: String? = null,
) {
    val active get() = when (status) {
        TaskStatus.WAITING_APPROVAL, TaskStatus.QUEUED, TaskStatus.RUNNING, TaskStatus.STOPPING, TaskStatus.SETTLING -> true
        else -> false
    }
    val canStop get() = status == TaskStatus.RUNNING && activity?.canStop == true
}

private val taskJson = Json { ignoreUnknownKeys = true }

internal enum class SubagentOwnership { NONE, OPEN, RUNNING }

/** Read only from the selected committed message. Previews, mirrors and legacy same-name tools
 * are not task handles. Never infer completion from the presence of output alone. */
fun UIMessage.subagentTask(index: Int) = subagentTask(index, null, SubagentOwnership.NONE)

internal fun UIMessage.subagentTask(
    index: Int,
    activity: RunActivity? = null,
    ownership: SubagentOwnership = SubagentOwnership.NONE,
): SubagentTask? {
    if (role != MessageRole.ASSISTANT || index !in 0 until (committedPartCount ?: parts.size)) return null
    val call = parts.getOrNull(index) as? UIMessagePart.Tool ?: return null
    if (!call.isLocallyOwned || call.toolName != "delegate_task") return null
    val stamp = call.delegation ?: return null
    val runId = stamp.runId
    val answerId = originalSite?.candidateId ?: id
    val request = call.input.takeIf { it.length <= MAX_TOOL_OUTPUT_CHARS }?.let {
        runCatching { taskJson.decodeFromString<DelegateTask>(it) }.getOrNull()
    }?.takeIf { it.task.length <= 4096 && it.profile.length <= 32 && (it.path?.length ?: 0) <= 1024 }
    val live = activity?.takeIf { it.parentId == answerId && it.runId == runId }
    // Approval updates the tool, not the parent's previous AWAITING_APPROVAL stop reason.
    val inFlight = (call.needsLocalHandling || ownership == SubagentOwnership.RUNNING) && !call.isInterrupted &&
        call.outcomeUnknown && call.approvalState == ToolApprovalState.Approved &&
        (stopReason == AssistantStopReason.RUNNING || stopReason == AssistantStopReason.AWAITING_APPROVAL)
    val openOwned = ownership == SubagentOwnership.OPEN && !call.isInterrupted && !call.outcomeUnknown &&
        !call.isExecuted && (stopReason == AssistantStopReason.RUNNING || stopReason == AssistantStopReason.AWAITING_APPROVAL)
    var result: SubagentResult? = null
    val status = when {
        inFlight && live?.canStop == true -> TaskStatus.RUNNING
        inFlight && live?.phase == RunPhase.STOPPING -> TaskStatus.STOPPING
        inFlight && live?.phase == RunPhase.RETURNED -> TaskStatus.SETTLING
        call.outcomeUnknown -> TaskStatus.UNKNOWN
        call.approvalState is ToolApprovalState.Denied -> TaskStatus.DENIED
        openOwned && call.approvalState is ToolApprovalState.Pending -> TaskStatus.WAITING_APPROVAL
        openOwned && !call.isExecuted -> TaskStatus.QUEUED
        call.isInterrupted || call.retired -> TaskStatus.INTERRUPTED
        call.isPending -> TaskStatus.WAITING_APPROVAL
        !call.isExecuted -> TaskStatus.QUEUED
        else -> {
            result = call.subagentResult(answerId)?.takeIf { it.profile == request?.profile }
            when (result?.status) {
                "completed" -> TaskStatus.COMPLETED
                "blocked" -> TaskStatus.BLOCKED
                "failed" -> TaskStatus.FAILED
                "timeout" -> TaskStatus.TIMEOUT
                "limited" -> TaskStatus.LIMITED
                "cancelled" -> TaskStatus.CANCELLED
                "truncated" -> TaskStatus.TRUNCATED
                else -> TaskStatus.UNAVAILABLE
            }
        }
    }
    return SubagentTask(
        answerId, runId, request, status, result, live,
        modelLabel = stamp.modelLabel?.takeIf { it.isNotBlank() && it.length <= 204 },
        workspaceRef = stamp.workspaceRef?.takeIf { it.length == 64 },
    )
}

internal fun UIMessagePart.Tool.subagentResult(parentId: Uuid): SubagentResult? {
    if (!isLocallyOwned || toolName != "delegate_task" || isInterrupted || outcomeUnknown ||
        approvalState != ToolApprovalState.Approved) return null
    val runId = delegation?.runId ?: return null
    val text = (output.singleOrNull() as? UIMessagePart.Text)?.text ?: return null
    if (text.length > MAX_TOOL_OUTPUT_CHARS) return null
    return runCatching { taskJson.decodeFromString<SubagentResult>(text) }.getOrNull()?.takeIf {
        it.parentId == parentId && it.runId == runId && it.steps >= 0 && it.toolCalls >= 0 && it.elapsedMs >= 0 &&
            it.sources.size <= 8 && it.sources.all { source -> source.isValidFor(it.profile) } &&
            it.summary.length <= 3000 && it.model.length <= 128 && (it.reason?.length ?: 0) <= 512 &&
            it.profile in setOf("review", "explore", "research")
    }
}
