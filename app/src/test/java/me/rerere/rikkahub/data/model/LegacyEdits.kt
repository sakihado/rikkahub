package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canContinueFromBreakpoint
import kotlin.uuid.Uuid

// Pre-cutover comparisons only. Never called from a live session.
/** Called only for real execution commits, never on preview, edit or branch selection. */
internal fun Conversation.commitExecution(nodeId: Uuid, message: UIMessage, terminal: Boolean = true): Conversation {
    val next = upsertMessage(nodeId, message)
    val middle = next.messageNodes.last().id != nodeId && config?.acp == null
    // In-flight tool checkpoints can still carry AWAITING_APPROVAL after the last decision.
    // Keep the cursor across them, including the barrier immediately before a write.
    val open = middle && (!terminal || message.stopReason == AssistantStopReason.RUNNING ||
        message.stopReason == AssistantStopReason.AWAITING_APPROVAL || message.canContinueFromBreakpoint())
    return next.withRegeneration(message.id.takeIf { open })
}

/** Abandoned, non-resumable calls must not become live on a later turn. Protocol replay
 * projects them as evidence; deleting the entire reply used to lose prior results, change
 * the selected candidate and discard usage. Never touch the candidate being regenerated. */
internal fun Conversation.closeAbandonedCalls(untilNode: Int = messageNodes.size): Conversation {
    var changed = false
    val nodes = messageNodes.mapIndexed { index, node ->
        if (index >= untilNode) return@mapIndexed node
        val reply = node.currentMessage
        val open = reply.getTools().filter { it.needsLocalHandling }
        if (open.isEmpty() || open.any { it.canResumeExecution }) return@mapIndexed node
        val closed = reply.copy(parts = reply.parts.map { part ->
            if (part is UIMessagePart.Tool && part.needsLocalHandling) part.copy(retired = true) else part
        })
        changed = true
        node.copy(messages = node.messages.mapIndexed { i, message -> if (i == node.selectIndex) closed else message })
    }
    return if (changed) copy(messageNodes = nodes) else this
}

internal fun Conversation.cancelInterruptedTools(): Conversation? {
    val lastNode = messageNodes.lastOrNull() ?: return null
    if (lastNode.candidates != null) return null
    val updatedMessage = lastNode.currentMessage.withInterruptedTools()
    if (updatedMessage === lastNode.currentMessage) return null
    return upsertMessage(lastNode.id, updatedMessage)
}
