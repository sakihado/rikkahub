package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.ai.SupplementTarget
import me.rerere.rikkahub.data.ai.owns
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.AssistantStopReason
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
