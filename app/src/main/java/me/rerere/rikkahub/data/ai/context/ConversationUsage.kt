package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.sum
import me.rerere.rikkahub.data.model.Conversation

/** Message usage is already a sum of tool steps. The billing ledger includes discarded attempts. */
internal data class ConversationUsage(
    val window: Int,
    val reported: Boolean,
    val limit: Int?,
    val turn: TokenUsage?,
    val branch: TokenUsage?,
)

internal fun Conversation.usageSummary(limit: Int?): ConversationUsage {
    val history = ContextHistory(this)
    val replies = history.branch.filter { it.role == MessageRole.ASSISTANT }
    val latest = history.active.lastOrNull()?.lastUsage?.takeIf {
        it.promptTokens > 0 && history.checkpoint == null && contextState.trimmed.isEmpty() &&
            contextState.summaries.isEmpty() && contextState.excludedMessages.isEmpty()
    }
    return ConversationUsage(
        latest?.let { it.promptTokens + it.completionTokens } ?: ContextProjection(history).historyTokens(),
        latest != null, limit?.takeIf { it > 0 }, replies.lastOrNull()?.usage,
        replies.fold(null as TokenUsage?) { total, message -> total.sum(message.usage) },
    )
}
