package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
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

/** 有工具调用在等待用户审批：这一轮还没结束，排队的消息要等审批完成后再发 */
internal val Conversation.isAwaitingToolApproval: Boolean
    get() = currentMessages.any { message -> message.getTools().any { it.isPending } }

/** 等待用户审批的工具调用，和 [isAwaitingToolApproval] 的判断一致 */
internal val Conversation.pendingToolCalls: List<UIMessagePart.Tool>
    get() = currentMessages.flatMap { message -> message.getTools().filter { it.isPending } }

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
