package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.CompletedBatch
import me.rerere.ai.util.HistoryTrimStats
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.rikkahub.data.model.ConversationContextPolicy

/** Pure decisions. Absolute trigger is a soft watermark; only the provider budget can block a request. */
internal object ContextPlanner {
    fun needsMaintenance(policy: ConversationContextPolicy, budget: RequestBudget) =
        policy.enabled && (!budget.fits || budget.inputTokens >= policy.triggerTokens.coerceAtLeast(1))

    fun trim(stats: HistoryTrimStats, keepRecentSteps: Int): List<TrimmableStepSize> = stats.steps
        .filterNot { it.trimmed }
        .groupBy { Triple(it.messageId, it.stepIndex, if (it.stepIndex == null) it.partIndex else 0) }
        .values.toList()
        .dropLast(keepRecentSteps.coerceAtLeast(1))
        .flatten()

    /** Only split an append-only in-flight reply at a verified batch boundary. No guessing on legacy calls. */
    fun completedPrefix(history: ContextHistory): CompletedBatch? {
        val tail = history.active.takeLast(2)
        if (tail.size != 2 || tail.first().role != MessageRole.USER) return null
        val reply = tail.last()
        if (reply.role != MessageRole.ASSISTANT || reply.committedPartCount != reply.parts.size) return null
        val calls = reply.parts.withIndex().filter { it.value is UIMessagePart.Tool }
        val groups = calls.groupBy { (it.value as UIMessagePart.Tool).stepIndex }
        if (null in groups || reply.getTools().any { !it.isExecuted || it.toolCallId.isBlank() }) return null
        val keep = history.state.policy.keepRecentAgentSteps.coerceAtLeast(1)
        val last = groups.values.toList().dropLast(keep).lastOrNull()?.last() ?: return null
        val tool = last.value as UIMessagePart.Tool
        val cut = last.index + 1 + tool.followingPartCount
        if (cut !in 1 until reply.parts.size) return null
        val offset = history.checkpoint?.batch?.takeIf { it.replyId == reply.id }?.throughParts ?: 0
        return CompletedBatch(tail.first().id, reply.id, offset + cut, tool.toolCallId)
    }

    /** A manual tail is a lower bound. Never leave a reply detached from its request. */
    fun compactableCount(messages: List<UIMessage>, keep: Int): Int {
        var cut = (messages.size - keep.coerceAtLeast(0)).coerceAtLeast(0)
        val open = messages.indexOfFirst { message ->
            message.getTools().any { !it.isExecuted } ||
                (message.committedPartCount != null && message.committedPartCount != message.parts.size)
        }
        if (open >= 0) cut = minOf(cut, open)
        while (cut > 0 && cut < messages.size && messages[cut].role != MessageRole.USER) cut--
        return cut
    }
}
