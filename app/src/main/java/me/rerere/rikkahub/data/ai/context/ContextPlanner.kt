package me.rerere.rikkahub.data.ai.context

import kotlin.uuid.Uuid
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canContinueFromBreakpoint
import me.rerere.ai.util.HistoryTrimStats
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.model.CompletedBatch
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.CoveredSlice

internal const val CONTEXT_TARGET_WATERMARK_PERCENT = 50
private const val POST_TRIM_WATERMARK_PERCENT = 85
internal const val RECENT_WORKSPACE_BUDGET_PERCENT = 15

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
    fun completedPrefixes(history: ContextHistory): List<CompletedBatch> {
        val tail = history.modelBranch.takeLast(2)
        if (tail.size != 2 || tail.first().role != MessageRole.USER) return emptyList()
        val reply = tail.last()
        if (reply.role != MessageRole.ASSISTANT || reply.committedPartCount != reply.parts.size) return emptyList()
        val calls = reply.parts.withIndex().filter { it.value is UIMessagePart.Tool }
        val groups = calls.groupBy { (it.value as UIMessagePart.Tool).stepIndex }
        if (null in groups || reply.getTools().any { !it.isExecuted || it.toolCallId.isBlank() }) return emptyList()
        val keep = history.state.policy.keepRecentAgentSteps.coerceAtLeast(1)
        if (groups.keys.filterNotNull().zipWithNext().any { (a, b) -> b <= a }) return emptyList()
        val offset = history.checkpoint?.batch?.takeIf { it.replyId == reply.id }?.throughParts ?: 0
        return groups.values.toList().dropLast(keep).mapNotNull { group ->
            val last = group.last()
            val tool = last.value as UIMessagePart.Tool
            val cut = last.index + 1 + tool.followingPartCount
            if (cut <= offset || cut !in 1 until reply.parts.size) return@mapNotNull null
            CompletedBatch(tail.first().id, reply.id, cut, tool.toolCallId)
        }
    }

    fun completedPrefix(history: ContextHistory): CompletedBatch? = completedPrefixes(history).lastOrNull()

    /** A manual tail is a lower bound. Never leave a reply detached from its request. */
    fun compactableCount(messages: List<UIMessage>, keep: Int): Int {
        var cut = (messages.size - keep.coerceAtLeast(0)).coerceAtLeast(0)
        val lastUser = messages.indexOfLast { it.role == MessageRole.USER }
        val open = messages.withIndex().indexOfFirst { (index, message) ->
            val inLatestTurn = lastUser < 0 || index >= lastUser
            message.stopReason == AssistantStopReason.RUNNING ||
                message.stopReason == AssistantStopReason.AWAITING_APPROVAL ||
                message.hasUncommittedParts ||
                (inLatestTurn && (message.parts.any { it.incomplete } || message.canContinueFromBreakpoint()))
        }
        if (open >= 0) cut = minOf(cut, open)
        while (cut > 0 && cut < messages.size && messages[cut].role != MessageRole.USER) cut--
        return cut
    }
}

/** One timeline, including tiny outputs and already folded calls, shared by both maintenance stages. */
internal class ProtectionWindow(val history: ContextHistory, budget: RequestBudget) {
    private val policy = history.state.policy
    val high = minOf(policy.triggerTokens, budget.inputLimit).coerceAtLeast(1)
    private fun percent(value: Int) = (high.toLong() * value / 100).toInt()
    val target = percent(CONTEXT_TARGET_WATERMARK_PERCENT)
    val recentBudget = percent(RECENT_WORKSPACE_BUDGET_PERCENT)

    // Only after maintenance has started. A small trim should not leave the next step at the trigger.
    fun needsHandoffAfterTrim(budget: RequestBudget) =
        !budget.fits || budget.inputTokens > percent(POST_TRIM_WATERMARK_PERCENT)

    private val messages = history.modelBranch
    val current = messages.indexOfLast { it.role == MessageRole.USER }.coerceAtLeast(0)
    private val timeline = history.units.filterNot { it.part.incomplete }.mapNotNull { it.batch }.distinct()
    val batches = timeline.takeLast(policy.keepRecentAgentSteps.coerceAtLeast(1)).toSet()
    var recentTokens = 0
        private set
    val recent = buildSet<Uuid> {
        // Protect the last complete turn even if its body alone exceeds the soft allowance.
        if (recentBudget <= 128) return@buildSet
        val start = messages.indexOfFirst { history.position(it) >= history.start }
        if (start < 0) return@buildSet
        var end = current
        while (end > start) {
            var begin = end - 1
            while (begin > start && messages[begin].role != MessageRole.USER) begin--
            val turn = messages.subList(begin, end)
            val tokens = turn.sumOf { message ->
                val body = history.units(message.id).filter { !it.covered && it.part is UIMessagePart.Text }
                if (body.any { it.representation == Representation.SUMMARY }) {
                    estimateText(history.summary(message)?.text.orEmpty()).toInt()
                } else body.sumOf { it.tokens }
            }
            if (isNotEmpty() && recentTokens + tokens > recentBudget) break
            recentTokens += tokens
            addAll(turn.map { it.id })
            end = begin
        }
    }
    fun soft(unit: ContextUnit) = unit.batch in batches || (unit.batch == null && unit.messageId in recent)
}

internal data class HandoffPlan(
    val count: Int,
    val batch: CompletedBatch?,
    val slices: List<CoveredSlice>,
    val projection: ContextProjection,
    val estimatedTokens: Int,
    val estimatedBytes: Long,
    val instructions: String,
    val inputTokens: Int = 0,
)

private data class TurnCut(val cursor: Int, val size: Int, val tokens: Long, val bytes: Long)

/** Progress over whole turns is independent of the sparse list of parts actually replaced. */
internal suspend fun ContextHistory.handoffPlan(
    window: ProtectionWindow?,
    keep: Int = 0,
    relax: Boolean = false,
    budget: HandoffBudget = HandoffBudget(),
    instructions: String = "",
): HandoffPlan? {
    // Choose boundaries on model-visible messages. Translate back only for the canonical cursor.
    val stop = if (window == null) {
        val kept = active.takeLast(keep.coerceAtLeast(0)).firstOrNull()
        val keepFrom = if (kept == null) modelBranch.size else modelBranch.indexOfFirst { it.id == kept.id }
        if (modelBranch.lastOrNull()?.role == MessageRole.USER) minOf(keepFrom, modelBranch.lastIndex) else keepFrom
    } else window.current
    var end = ContextPlanner.compactableCount(modelBranch, modelBranch.size - stop)
    if (window != null && !relax) {
        val firstRecent = modelBranch.indexOfFirst { it.id in window.recent }
        if (firstRecent >= 0) end = minOf(end, firstRecent)
    }
    val slices = mutableListOf<CoveredSlice>()
    val source = mutableListOf<UIMessage>()
    val cuts = mutableListOf<TurnCut>()
    var tokens = 0L
    var bytes = 0L
    suspend fun select(message: UIMessage, limit: Int = message.parts.size) {
        val group = units(message.id).take(limit).filterNot { it.covered }
        val available = group.filterNot { it.hard || (!relax && window?.soft(it) == true) }
        if (available.isEmpty()) return
        // Never split a signed replay, incomplete execution, trailing protocol parts, or a multi-call group containing a decision.
        val locked = (group - available.toSet()).mapNotNull { it.batch }.toSet()
        if (available.size != group.size && group.any { !it.part.metadata.isNullOrEmpty() ||
                it.part.incomplete ||
                it.part is UIMessagePart.Reasoning || it.part is UIMessagePart.Tool &&
                it.part.followingPartCount > 0 }) return
        val selected = available.filterNot { it.batch in locked }.mapTo(linkedSetOf()) { it.index }
        if (selected.isEmpty()) return
        val part = project(message) { it.index in selected } ?: return
        if (part.parts.all { it is UIMessagePart.Reasoning }) return
        // Trim flags are not the payload. Count only visible content and do not credit a retained
        // message's envelope or the interruption note added specifically for the summarizer.
        val visible = listOf(part).requestHistory().expandNotices()
        if (visible.isEmpty()) return
        val partial = selected.size < units(message.id).count { !it.covered }
        tokens += visible.messageTokens() - if (partial) 6L else 0L
        if (budget.needBytes > 0) bytes += visible.bodyBytes(budget.provider, exact = true) - if (partial) 32L else 0L
        source += if (part.stopReason in TERMINAL_INTERRUPTED_STOPS) {
            part.copy(
                parts = part.parts + UIMessagePart.Text(
                    "[Note: Assistant response ended early (${part.stopReason}); do not treat unfinished statements as completed.]",
                ),
            )
        } else {
            part
        }
        slices += CoveredSlice(message.id, selected.toList())
    }
    var cursor = start
    // Reconsider past exceptions only after their protection has actually been removed.
    for (i in 0 until end) {
        select(modelBranch[i])
        val next = modelBranch.getOrNull(i + 1)
        val boundary = next?.let { position(it) } ?: branch.size
        if (boundary >= start && (i + 1 == end || next?.role == MessageRole.USER)) {
            cursor = boundary
            if (slices.isNotEmpty()) {
                cuts += TurnCut(cursor, slices.size, tokens, bytes)
                if (tokens >= budget.needTokens && bytes >= budget.needBytes) break
            }
        }
    }
    if (cuts.isNotEmpty()) {
        return budget.fit(cuts.size, manual = window == null) { index ->
            val cut = cuts[index]
            HandoffPlan(
                cut.cursor - start, null, slices.take(cut.size), ContextProjection(checkpoint, source.take(cut.size)),
                cut.tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), cut.bytes, instructions,
            )
        }
    }
    if (window == null || modelBranch.getOrNull(window.current)?.let { position(it) } != cursor) return null
    val prefixes = ContextPlanner.completedPrefixes(this)
    val question = project(modelBranch[window.current]) { true } ?: return null
    val batchPrompt = "Summarize completed tool batches only. The current task continues."
    return budget.fit(prefixes.size, manual = false) { index ->
        val batch = prefixes[index]
        source.clear()
        slices.clear()
        tokens = 0L
        bytes = 0L
        select(modelBranch.last(), batch.throughParts)
        if (slices.isEmpty()) return@fit null
        // The question provides context for the summary but stays live in the chat.
        val projection = ContextProjection(checkpoint, listOf(question) + source)
        HandoffPlan(cursor - start, batch, slices.toList(), projection,
            tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), bytes, batchPrompt)
    }
}
