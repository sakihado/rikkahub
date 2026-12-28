package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.ai.SupplementTarget
import me.rerere.rikkahub.data.ai.owns
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.canContinueFromBreakpoint
import kotlin.uuid.Uuid

/** 按 messageId 替换当前选中的那条消息的内容；找不到时原样返回。 */
internal fun Conversation.updateMessageById(
    messageId: Uuid,
    transform: (UIMessage) -> UIMessage,
): Conversation {
    var changed = false
    val nodes = messageNodes.map { node ->
        if (node.messages.none { it.id == messageId }) {
            node
        } else {
            val newMessages = node.messages.map { message ->
                if (message.id == messageId) transform(message) else message
            }
            if (newMessages == node.messages) {
                node
            } else {
                changed = true
                node.copy(messages = newMessages)
            }
        }
    }
    return if (changed) copy(messageNodes = nodes) else this
}

/** The last selected answer is the normal execution site. Earlier selected candidates
 * are transcript only, unless a regeneration actually committed there and is still open. */
internal val Conversation.replyNode: MessageNode?
    get() {
        val cursor = contextState.regeneratingReplyId
        val node = cursor?.let { id -> messageNodes.singleOrNull { it.currentMessage.id == id } }
            ?: messageNodes.lastOrNull()
        return node?.takeIf { it.role == MessageRole.ASSISTANT }
    }

internal fun Conversation.withRegeneration(id: Uuid?): Conversation =
    if (id == contextState.regeneratingReplyId) this else copy(contextState = contextState.copy(regeneratingReplyId = id))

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

internal val Conversation.pendingToolCalls: List<UIMessagePart.Tool>
    get() {
        val node = replyNode ?: return emptyList()
        val candidate = node.selectedCandidate
        if (candidate != null) {
            val owner = candidate.execution ?: return emptyList()
            if (!owns(SupplementTarget(node.id, candidate.id, owner)) ||
                candidate.settlement?.reason != AssistantStopReason.AWAITING_APPROVAL) return emptyList()
            val ordinal = candidate.originals.count { it is ModelResponse }
            return candidate.calls.values.filter { it.isPending }.map { it.tool(ordinal) }
        }
        val reply = node.currentMessage
        if (reply.id in contextState.excludedMessages || config?.acp != null) return emptyList()
        // A new-format edited candidate has no committed boundary. A real legacy card can
        // lack both fields; it still has to pass the existing per-capability binding.
        if (reply.committedPartCount == null && reply.executionSegments.isNotEmpty()) return emptyList()
        if (reply.committedPartCount != null && reply.committedPartCount != reply.parts.size) return emptyList()
        return reply.getTools().filter { it.isPending }
    }

internal val Conversation.isAwaitingToolApproval: Boolean get() = pendingToolCalls.isNotEmpty()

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
