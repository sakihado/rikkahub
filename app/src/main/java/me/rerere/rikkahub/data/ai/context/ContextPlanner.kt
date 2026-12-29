package me.rerere.rikkahub.data.ai.context

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canContinueFromBreakpoint
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.ai.util.hasLocalTimeline
import me.rerere.ai.util.localPrefixLimit
import me.rerere.rikkahub.data.model.CompletedBatch

internal object ContextPlanner {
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
    fun completedPrefixes(
        history: ContextHistory,
        replyId: Uuid? = null,
        keepSteps: Int = history.state.policy.keepRecentAgentSteps,
    ): List<CompletedBatch> {
        val messages = history.modelBranch
        val index = if (replyId == null) messages.lastIndex else history.modelPositions[replyId] ?: return emptyList()
        if (index < 1) return emptyList()
        if (messages[index].originalSite != null) {
            val cuts = originalCuts(history, messages[index], keepSteps)
            return if (replyId == null) cuts else cuts.filter { it.replyId == replyId }
        }
        val user = messages[index - 1]
        val reply = messages[index]
        if (user.role != MessageRole.USER || reply.role != MessageRole.ASSISTANT ||
            reply.committedPartCount != reply.parts.size || history.position(reply) != history.position(user) + 1 ||
            !reply.hasLocalTimeline()) return emptyList()
        val groups = history.units(reply.id).filter { it.part is UIMessagePart.Tool }.groupBy { it.batch }
        val limit = reply.localPrefixLimit()
        // A retired step closes a range. The next range can be maintained independently
        // without cutting through a decision, an uncertain result or any of its siblings.
        val finished = groups.values.takeWhile { group -> group.none { it.part.incomplete } }
        val keep = if (index == messages.lastIndex) keepSteps.coerceAtLeast(1) else 0
        var remaining = finished.count { group -> group.none { it.part.retiredCall } }
        return buildList {
            var blocked = false
            for (group in finished) {
                if (group.any { it.part.retiredCall }) {
                    blocked = false
                    continue
                }
                if (remaining-- <= keep) break
                if (group.any { it.hard }) blocked = true
                if (blocked || group.all { it.covered }) continue
                val last = group.last()
                val tool = last.part as UIMessagePart.Tool
                val cut = last.index + 1 + tool.followingPartCount
                if (cut <= limit && cut in 1 until reply.parts.size) {
                    add(CompletedBatch(user.id, reply.id, cut, tool.toolCallId))
                }
            }
        }
    }

    /** A v2 cut ends at a response, including its signed tail. Never persist a running total
     * of blocks across responses. Only complete local batches count toward the recent window. */
    private fun originalCuts(history: ContextHistory, target: UIMessage, keepSteps: Int): List<CompletedBatch> {
        val question = target.originalSite?.questionId ?: return emptyList()
        if (history.excluded(question)) return emptyList()
        val rows = history.modelBranch.filter { it.answerOrInput == target.answerOrInput }
        val batches = rows.filter { it.getTools().isNotEmpty() }
        val keep = if (rows.last() == history.modelBranch.last()) keepSteps.coerceAtLeast(1) else 0
        return batches.dropLast(keep).mapNotNull { row ->
            val tools = row.getTools()
            if (tools.any { !it.isLocallyOwned || it.lacksFinalResult } ||
                history.limits[row.id]?.trim == false || !row.hasLocalTimeline() ||
                row.localPrefixLimit() < row.parts.size || history.units(row.id).none { !it.covered }) return@mapNotNull null
            CompletedBatch(question, row.id, row.parts.size, tools.last().toolCallId)
        }
    }

    fun completedPrefix(history: ContextHistory): CompletedBatch? = completedPrefixes(history).lastOrNull()

    /** A manual tail is a lower bound. Never leave a reply detached from its request. */
    fun compactableCount(messages: List<UIMessage>, keep: Int): Int {
        var cut = (messages.size - keep.coerceAtLeast(0)).coerceAtLeast(0)
        val lastUser = messages.indexOfLast { it.startsTurn }
        val open = messages.withIndex().indexOfFirst { (index, message) ->
            val inLatestTurn = lastUser < 0 || index >= lastUser
            message.stopReason == AssistantStopReason.RUNNING ||
                message.stopReason == AssistantStopReason.AWAITING_APPROVAL ||
                message.hasUncommittedParts ||
                (inLatestTurn && (message.parts.any { it.incomplete } || message.canContinueFromBreakpoint()))
        }
        if (open >= 0) cut = minOf(cut, open)
        while (cut > 0 && cut < messages.size && !messages[cut].startsTurn) cut--
        return cut
    }
}

/** One timeline, including tiny outputs and already folded calls, shared by both maintenance stages. */
internal class ProtectionWindow(
    val history: ContextHistory,
    private val budget: RequestBudget,
    keep: Int = 0,
    private val rejected: Boolean = false,
    options: MaintenanceOptions? = null,
) {
    private val policy = history.state.policy
    val before = budget.inputTokens
    val keepSteps = (options?.keepSteps ?: policy.keepRecentAgentSteps).coerceAtLeast(1)
    val manual = options?.let { ManualSelection(history, it, keepSteps) }
    private val turns = options?.keepTurns ?: if (options != null && options.scope != MaintenanceScope.AUTO) 0 else null
    private val protectActive = options?.protectActive != false
    private val extra = options?.protect.orEmpty().flatMapTo(mutableSetOf()) { history.cards[it]?.ids ?: listOf(it) }
    val high = minOf(policy.triggerTokens.takeIf { it > 0 } ?: Int.MAX_VALUE, budget.inputLimit,
        if (rejected) budget.inputTokens else Int.MAX_VALUE)

    private val messages = history.modelBranch
    val current = messages.questionStart
    val kept = if (keep > 0) history.active.takeLast(keep).mapTo(mutableSetOf()) { it.id } else emptySet()
    private val groups = history.units.filter { it.batch != null }.groupBy { checkNotNull(it.batch) }
    private val materials by lazy { history.materialUses(batches) }
    fun material(unit: ContextUnit) = materials[unit.messageId to unit.index] ?: MaterialUse.ORDINARY
    private val locked = groups.filterValues { units -> units.any { it.hard } }.keys
    private val active by lazy {
        if (!protectActive) return@lazy emptySet()
        groups.filterValues { units -> units.any { material(it) == MaterialUse.ACTIVE } }.keys
    }
    private val uncertain = messages.filterIndexed { index, message ->
        val live = message.stopReason == AssistantStopReason.RUNNING ||
            message.stopReason == AssistantStopReason.AWAITING_APPROVAL
        when {
            message.hasUncommittedParts || live && message.committedPartCount == null -> true
            message.hasLocalTimeline() -> false
            else -> live || index > current || message.getTools().any { it.stepIndex != null || it.incomplete }
        }
    }.mapTo(mutableSetOf()) { it.id }
    // Settled legacy / server results can be referenced as a whole. Do not invent Agent steps for them.
    private val timeline = groups.filter { (key, units) ->
        key.step != null && key.messageId !in uncertain && units.none { it.part.lacksFinalResult }
    }.keys.toList()
    val batches = timeline.takeLast(keepSteps).toSet()
    val latest = timeline.lastOrNull()?.takeIf { it.messageId == messages.lastOrNull()?.id }

    // Plan for the next addition, not a fixed fraction of a model window. Without a comparable
    // report use the latest complete batches. A run of calls should have room for another two.
    private val running = timeline.takeLast(2).takeLastWhile { history.byId[it.messageId]?.answerOrInput == history.byId[latest?.messageId]?.answerOrInput }
    private val horizon = if (running.size > 1) 2 else 1
    private val runway = run {
        val batch = running.maxOfOrNull { key ->
            groups.getValue(key).sumOf {
                if (it.covered || it.representation == Representation.REFERENCE) 0L else it.tokens.toLong()
            }
        } ?: 0L
        val growth = maxOf(256L, budget.trend.growth.toLong(), batch)
        // One exceptional result must not empty a small window. This is a cap on speculation,
        // not a trigger or an output reservation (inputLimit already accounts for output).
        minOf(budget.inputLimit / 3L, growth * horizon + budget.trend.error).toInt()
    }
    val requested = options?.target(before)
    val target = requested?.coerceAtLeast(0) ?: minOf(budget.inputTokens, high - minOf(runway, high / 3))
    // When borrowing protected material, release only what is needed to keep working, not
    // everything above a possibly much smaller user preference.
    val emergencyTarget = if (rejected) target else budget.inputLimit - runway
    val recentBudget = minOf(maxOf(4096, runway), (high - 1024).coerceAtLeast(0))

    /** Unknown value is not redundancy, regardless of accumulated size. */
    fun localBatch(candidates: List<List<TrimmableStepSize>>): List<List<TrimmableStepSize>> = candidates.filter { group ->
        val first = group.first()
        val key = history.units(first.messageId)[first.partIndex].batch
        groups[key].orEmpty().all { it.covered || it.representation == Representation.REFERENCE || material(it) < MaterialUse.ORDINARY }
    }.takeIf { usefulBatch(it.sumOf { group -> group.sumOf { step -> step.savedTokens } }) }.orEmpty()

    fun usefulBatch(savings: Long) = savings >= 1024 && worthwhile(savings)

    fun remaining(now: RequestBudget) = now.inputLimit - runway - now.inputTokens
    fun tight(now: RequestBudget) = remaining(now) < 0

    fun pressure(now: RequestBudget): String? = when {
        requested != null -> if (now.inputTokens > target) "goal" else null
        now.bodyBytes > now.bodyLimit -> "bytes"
        !now.fits -> "window"
        rejected && now.inputTokens >= budget.inputTokens -> "rejected"
        tight(now) -> "headroom"
        policy.triggerTokens > 0 && now.inputTokens >= policy.triggerTokens -> "preference"
        else -> null
    }

    fun urgent(now: RequestBudget) = !now.canSendChat || rejected && now.inputTokens >= budget.inputTokens

    // The warm-prefix penalty only applies to discretionary rewrites. Never subtract cached tokens
    // from the input budget. Compare one prefix rewrite with a short horizon of avoided input.
    fun worthwhile(savings: Long, cost: Long = 0): Boolean {
        val rewrite = if (budget.trend.warm) budget.trend.cacheRead else 0
        return savings * (horizon + 1) > cost + rewrite
    }

    fun soft(batch: BatchKey?) = batch in batches || batch in active

    fun protected(id: Uuid) = id in kept || id in extra || turns != null && id in recent

    fun allows(unit: ContextUnit) = !protected(unit.messageId) && manual?.includes(unit) != false

    fun protectsActive(unit: ContextUnit) = protectActive && material(unit) == MaterialUse.ACTIVE

    fun permitsTrim(unit: ContextUnit, relax: Boolean = false) = unit.canTrim && allows(unit) &&
        unit.messageId !in uncertain && unit.batch !in locked && (relax || unit.batch !in active)

    var recentTokens = 0
        private set
    val recent = buildSet<Uuid> {
        // Protect the last complete turn even if its body alone exceeds the soft allowance.
        if (turns == 0 || turns == null && recentBudget == 0) return@buildSet
        var count = 0
        var end = current
        while (end > 0) {
            var begin = end - 1
            while (begin > 0 && !messages[begin].startsTurn) begin--
            val turn = messages.subList(begin, end)
            end = begin
            if (turn.all { message -> history.units(message.id).all { it.covered } }) continue
            val tokens = turn.sumOf { message ->
                val body = history.units(message.id).filter { !it.covered && it.part is UIMessagePart.Text }
                if (body.any { it.representation == Representation.SUMMARY }) {
                    estimateText(history.summary(message)?.text.orEmpty()).toInt()
                } else body.sumOf { it.tokens }
            }
            if (turns?.let { count >= it } ?: (isNotEmpty() && recentTokens + tokens > recentBudget)) break
            count++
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
