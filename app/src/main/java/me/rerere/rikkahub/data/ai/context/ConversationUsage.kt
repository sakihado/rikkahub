package me.rerere.rikkahub.data.ai.context

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.sum
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.label
import me.rerere.rikkahub.utils.JsonInstant

/** Message usage is already a sum of tool steps. The billing ledger includes discarded attempts. */
internal data class ConversationUsage(
    val window: Int,
    val reported: Boolean,
    val limit: Int?,
    val turn: TokenUsage?,
    val branch: TokenUsage?,
    val lastRequest: TokenUsage?,
    val lastSource: String?,
    val estimatedNext: Int,
)

/** Stable across restart. Omit the growing reply; its input prefix is already in the step budget. */
internal fun ContextHistory.windowKey(chat: Conversation, end: Int = branch.size): String = fingerprint(buildString {
    append(chat.assistantId).append(':').append(chat.customSystemPrompt).append(':').append(chat.workspaceCwd)
    // Recording the bound first-send preference does not change the compiled prefix.
    append(JsonInstant.encodeToString(chat.config?.copy(pendingFirstSend = false)))
    append(JsonInstant.encodeToString(state.copy(records = emptyList(), lastUnproductiveSource = null)))
    val growing = branch.getOrNull(end - 1)?.takeIf { it.role == MessageRole.ASSISTANT ||
        it.originalSite?.questionId != null }?.answerOrInput
    for (i in 0 until end) {
        val message = branch[i]
        if (message.answerOrInput == growing) break
        append(message.id).append(':').append(message.version()).append(message.ignoreGoogleThoughtSignatures)
    }
})

internal fun Conversation.usageSummary(
    limit: Int?,
    selected: ExecutionSource? = null,
    estimateHistory: () -> Int = { ContextProjection(ContextHistory(this)).historyTokens() },
): ConversationUsage {
    val config = this.config
    val history = ContextHistory(this)
    val replies = history.branch.filter { it.role == MessageRole.ASSISTANT }
    val tail = history.branch.lastOrNull()?.takeIf { message ->
        message.role == MessageRole.ASSISTANT && !history.excluded(message.id) &&
            message.stopReason !in TERMINAL_INTERRUPTED_STOPS && config?.acp == null &&
            message.emptyRequestSource == null &&
            (message.executionSegments.isEmpty() || selected != null && message.lastRequestSource?.sameTarget(selected) == true) &&
            (message.modelId == null || config == null || message.modelId == config.modelId) &&
            (message.windowKey?.let { it.substringBefore(':') == history.windowKey(this) } ?: (
                history.checkpoint == null && contextState.work.isEmpty() && contextState.agreements.isEmpty() &&
                    contextState.trimmed.isEmpty() && contextState.retain.isEmpty() &&
                    contextState.summaries.isEmpty() && contextState.excludedMessages.isEmpty() &&
                    messageNodes.dropLast(1).none { it.messages.size > 1 }
                ))
    }
    val output = tail?.let { it.parts.drop(it.outputStart.coerceAtLeast(0)) }.orEmpty()
    val report = tail?.lastRequestUsage()?.takeUnless {
        output.any { it is UIMessagePart.Tool && it.isExecuted || it is UIMessagePart.Notice }
    }
    // Display-only approximation. Only prepareStep sees the compiled prompt and can validate a prefix.
    val last = tail?.lastUsage ?: tail?.lastRequestUsage()
    val input = last?.reportedInput?.takeUnless { reported ->
        tail?.estimatedInput?.let { reported.looksAggregated(it, tail.newInputMedia) } == true
    } ?: tail?.estimatedInput
    val estimate = if (input != null) {
        (input + estimateParts(output)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    } else estimateHistory()
    val measured = report?.takeIf { input == it.reportedInput }
    val window = measured?.let { it.promptTokens + it.completionTokens } ?: estimate
    val total = replies.fold(null as TokenUsage?) { sum, message -> sum.sum(message.usage) }
    val missing = replies.any { message ->
        (message.usage == null && (message.stepCount ?: 0) > 0) ||
            (message.usage == null && message.stopReason !in TERMINAL_INTERRUPTED_STOPS && message.parts.isNotEmpty())
    }
    // The last committed report is a fact even when it cannot calibrate the *next* request.
    val latest = replies.lastOrNull { (it.stepCount ?: 0) > 0 || it.usage != null || it.lastUsage != null }
    return ConversationUsage(
        window, measured != null, limit?.takeIf { it > 0 && config?.acp == null },
        history.branch.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.let { latest ->
            replies.takeLastWhile { it.answerOrInput == latest.answerOrInput }
                .fold(null as TokenUsage?) { sum, response -> sum.sum(response.usage) }
        },
        if (missing) total?.copy(partial = true, details = null) else total,
        latest?.lastUsage ?: latest?.lastRequestUsage(), latest?.lastRequestSource?.label(), estimate,
    )
}

/** Observations, not attributed savings. Never infer zero cache use from an absent report. */
@Serializable
data class MaintenanceFollowUp(val cacheRead: Int?, val historyReads: Int?)

internal fun ContextHistory.maintenanceFollowUp(): MaintenanceFollowUp? {
    val since = state.records.lastOrNull()?.time ?: return null
    val reply = modelBranch.lastOrNull { it.role == MessageRole.ASSISTANT && !it.isSynthetic }
    val finished = reply?.finishedAt?.toInstant(TimeZone.currentSystemDefault())?.toEpochMilliseconds()
    val usage = reply?.lastUsage?.takeIf { finished != null && finished > since && !it.partial }
    var reads = 0
    for (message in modelBranch) {
        if (message.isSynthetic || message.role != MessageRole.ASSISTANT) continue
        for (part in message.parts) {
            if (part is UIMessagePart.Tool && part.toolName == "conversation_history" && part.isLocallyOwned &&
                !part.lacksFinalResult && (part.finishedAt?.toEpochMilliseconds() ?: continue) > since) reads++
        }
    }
    return MaintenanceFollowUp(usage?.details?.cacheRead, reads.takeIf { it > 0 || finished != null && finished > since })
}
