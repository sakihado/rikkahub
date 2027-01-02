package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.executionSource
import me.rerere.rikkahub.data.model.Conversation

/** A restored size observation is never a cache hit, nor a waiver of a local hard limit.
 * Legacy reports remain available to the UI but cannot certify a replay prefix. */
internal fun PreparedModelRequest.restoreUsage(
    history: ContextHistory,
    chat: Conversation,
    provider: ProviderSetting,
): RequestBudget {
    val prefix = budget.prefix ?: return budget
    if (prefix.media.isNotEmpty() || chat.config?.acp != null) return budget
    // Only the reserved answer at the current tip is transparent. A genuine empty,
    // unreported or interrupted response must stop recovery, not expose an older bill.
    val index = history.branch.indexOfLast { it.role == MessageRole.ASSISTANT && it.originalSite?.answerCursor != true }
    val reply = history.branch.getOrNull(index) ?: return budget
    val source = reply.lastRequestSource ?: return budget
    if (history.excluded(reply.id) || reply.isSynthetic || reply.hasUncommittedParts || reply.emptyRequestSource != null ||
        reply.stopReason in TERMINAL_INTERRUPTED_STOPS ||
        !source.sameTarget(provider.executionSource(step.params.model, step.params.customHeaders))) return budget
    val input = reply.lastUsage?.reportedInput ?: return budget
    val keys = reply.windowKey?.split(':', limit = 4) ?: return budget
    if (keys.size != 4 || keys[0] != history.windowKey(chat, index + 1)) return budget
    val count = keys[1].toIntOrNull()?.takeIf { it in 1..prefix.boundaries.size } ?: return budget
    if (prefix.digest(count) != keys[2]) return budget
    val previous = keys[3].toLongOrNull()?.takeIf { it in 0..budget.localTokens.toLong() } ?: return budget
    // Compare like with like: a large suffix added after this step must not hide an aggregate bill.
    val expected = reply.estimatedInput ?: previous.toInt()
    if (reply.lastUsage.inputReport(previous.toInt(), expected, reply.newInputMedia, bound = true) != InputReport.SINGLE) {
        // The verified old estimate may contain a positive safety margin. Do not restore
        // a discount or make this a measured base for a discretionary handoff.
        val margin = (expected - previous).coerceAtLeast(0L)
        val safe = (budget.localTokens + margin).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return budget.copy(inputTokens = safe, ignoredInput = input)
    }
    val next = (input + budget.localTokens.toLong() - previous).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    if (!budget.fits && next < budget.inputTokens) return budget
    return budget.copy(inputTokens = next, reportedBase = input, restored = true)
}
