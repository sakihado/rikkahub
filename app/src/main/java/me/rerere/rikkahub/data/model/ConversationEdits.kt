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

/**
 * 去掉还有未执行、又没法继续执行的工具调用的消息（比如还在等待审批），这样的消息发给模型会被拒绝。
 * 已经批准、拒绝或回答过的工具调用之后会继续执行，保留。只处理下标小于 [untilNode] 的节点。
 */
internal fun Conversation.withoutUnresumableToolCalls(untilNode: Int = messageNodes.size, resumeMessageId: Uuid? = null): Conversation {
    val nodes = messageNodes.mapIndexedNotNull { index, node ->
        if (index >= untilNode || (index == messageNodes.lastIndex && node.currentMessage.id == resumeMessageId)) {
            return@mapIndexedNotNull node
        }
        val unexecuted = node.currentMessage.getTools().filter { it.isLocallyOwned && !it.isExecuted }
        if (unexecuted.isEmpty() || unexecuted.any { it.canResumeExecution }) return@mapIndexedNotNull node
        val messages = node.messages.filter { it.id != node.currentMessage.id }
        if (messages.isEmpty()) return@mapIndexedNotNull null
        node.copy(messages = messages, selectIndex = (node.selectIndex - 1).coerceIn(messages.indices))
    }
    return if (nodes == messageNodes) this else copy(messageNodes = nodes)
}
