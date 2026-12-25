package me.rerere.rikkahub.data.ai.context

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canContinueFromBreakpoint
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.ai.util.hasReliableSteps
import me.rerere.rikkahub.data.model.CompletedBatch
import me.rerere.rikkahub.data.model.ConversationContextPolicy

internal const val CONTEXT_TARGET_WATERMARK_PERCENT = 50
private const val POST_TRIM_WATERMARK_PERCENT = 85
internal const val RECENT_WORKSPACE_BUDGET_PERCENT = 15

/** Pure decisions. Absolute trigger is a soft watermark; only the provider budget can block a request. */
internal object ContextPlanner {
    fun needsMaintenance(policy: ConversationContextPolicy, budget: RequestBudget) =
        policy.enabled && (!budget.fits || budget.inputTokens >= policy.triggerTokens.coerceAtLeast(1))

    /** Eligibility is independent of the trigger. Keep parallel calls together even when only one is large. */
    fun trim(window: ProtectionWindow, candidates: List<TrimmableStepSize>): List<List<TrimmableStepSize>> =
        candidates.filter { step ->
            val unit = window.history.units(step.messageId)[step.partIndex]
            window.permitsTrim(unit, relax = true)
        }.groupBy { window.history.units(it.messageId)[it.partIndex].batch }.values.sortedBy { group ->
            // Stable within a priority. A duplicate cannot demote an unrelated sibling.
            group.maxOf { window.material(window.history.units(it.messageId)[it.partIndex]) }
        }

    /** Only cut an append-only reply at the end of a verified, complete step, including its protocol tail. */
    fun completedPrefixes(history: ContextHistory, replyId: Uuid? = null): List<CompletedBatch> {
        val messages = history.modelBranch
        val index = if (replyId == null) messages.lastIndex else messages.indexOfFirst { it.id == replyId }
        if (index < 1) return emptyList()
        val user = messages[index - 1]
        val reply = messages[index]
        if (user.role != MessageRole.USER || reply.role != MessageRole.ASSISTANT ||
            reply.committedPartCount != reply.parts.size || history.position(reply) != history.position(user) + 1 ||
            !reply.hasReliableSteps()) return emptyList()
        val groups = history.units(reply.id).filter { it.part is UIMessagePart.Tool }.groupBy { it.batch }
        val complete = groups.values.takeWhile { group -> group.none { it.part.incomplete } }
        val covered = history.units(reply.id).takeWhile { it.covered }.size
        // The shared window also protects recent groups across messages. For the live reply never
        // relax its own last batches, even under a hard limit.
        val keep = if (index == messages.lastIndex) history.state.policy.keepRecentAgentSteps.coerceAtLeast(1) else 0
        return complete.dropLast(keep)
            .takeWhile { group -> group.none { it.hard } }
            .mapNotNull { group ->
                val last = group.last()
                val tool = last.part as UIMessagePart.Tool
                val cut = last.index + 1 + tool.followingPartCount
                if (cut <= covered || cut !in 1 until reply.parts.size) return@mapNotNull null
                CompletedBatch(user.id, reply.id, cut, tool.toolCallId)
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
internal class ProtectionWindow(val history: ContextHistory, budget: RequestBudget, keep: Int = 0) {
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
    val kept = history.active.takeLast(keep.coerceAtLeast(0)).mapTo(mutableSetOf()) { it.id }
    private val groups = history.units.filter { it.batch != null }.groupBy { checkNotNull(it.batch) }
    private val materials by lazy { history.materialUses(batches) }
    fun material(unit: ContextUnit) = materials[unit.messageId to unit.index] ?: MaterialUse.ORDINARY
    private val locked = groups.filterValues { units -> units.any { it.hard } }.keys
    private val active by lazy {
        groups.filterValues { units -> units.any { material(it) == MaterialUse.ACTIVE } }.keys
    }
    private val uncertain = messages.filterIndexed { index, message ->
        val live = message.stopReason == AssistantStopReason.RUNNING ||
            message.stopReason == AssistantStopReason.AWAITING_APPROVAL
        when {
            message.hasUncommittedParts || live && message.committedPartCount == null -> true
            message.hasReliableSteps() -> false
            else -> live || index > current || message.getTools().any { it.stepIndex != null || it.incomplete }
        }
    }.mapTo(mutableSetOf()) { it.id }
    // Settled legacy / server results can be referenced as a whole. Do not invent Agent steps for them.
    private val timeline = groups.filter { (key, units) ->
        key.step != null && key.messageId !in uncertain && units.none { it.part.incomplete }
    }.keys.toList()
    val batches = timeline.takeLast(policy.keepRecentAgentSteps.coerceAtLeast(1)).toSet()
    val latest = timeline.lastOrNull()?.takeIf { it.messageId == messages.lastOrNull()?.id }

    fun soft(batch: BatchKey?) = batch in batches || batch in active

    fun permitsTrim(unit: ContextUnit, relax: Boolean = false) = unit.canTrim && unit.messageId !in kept &&
        unit.messageId !in uncertain && unit.batch !in locked && (relax || unit.batch !in active)

    var recentTokens = 0
        private set
    val recent = buildSet<Uuid> {
        // Protect the last complete turn even if its body alone exceeds the soft allowance.
        if (recentBudget <= 128) return@buildSet
        var end = current
        while (end > 0) {
            var begin = end - 1
            while (begin > 0 && messages[begin].role != MessageRole.USER) begin--
            val turn = messages.subList(begin, end)
            end = begin
            if (turn.all { message -> history.units(message.id).all { it.covered } }) continue
            val tokens = turn.sumOf { message ->
                val body = history.units(message.id).filter { !it.covered && it.part is UIMessagePart.Text }
                if (body.any { it.representation == Representation.SUMMARY }) {
                    estimateText(history.summary(message)?.text.orEmpty()).toInt()
                } else body.sumOf { it.tokens }
            }
            if (isNotEmpty() && recentTokens + tokens > recentBudget) break
            recentTokens += tokens
            addAll(turn.map { it.id })
        }
    }

    fun turnEnd(relax: Boolean): Int {
        val stop = (0 until current).firstOrNull { i ->
            messages[i].id in kept || !relax && messages[i].id in recent
        } ?: current
        return ContextPlanner.compactableCount(messages, messages.size - stop)
    }
}
