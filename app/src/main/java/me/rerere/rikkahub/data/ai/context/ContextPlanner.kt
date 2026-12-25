package me.rerere.rikkahub.data.ai.context

import kotlin.uuid.Uuid
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canContinueFromBreakpoint
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.ai.util.hasReliableSteps
import me.rerere.ai.util.isAttachmentPart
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
    fun completedPrefixes(history: ContextHistory): List<CompletedBatch> {
        val tail = history.modelBranch.takeLast(2)
        if (tail.size != 2 || tail.first().role != MessageRole.USER) return emptyList()
        val reply = tail.last()
        if (reply.role != MessageRole.ASSISTANT || reply.committedPartCount != reply.parts.size ||
            history.position(reply) != history.position(tail.first()) + 1 || !reply.hasReliableSteps()) return emptyList()
        val groups = history.units(reply.id).filter { it.part is UIMessagePart.Tool }.groupBy { it.batch }
        val complete = groups.values.takeWhile { group -> group.none { it.part.incomplete } }
        val offset = history.checkpoint?.batch?.takeIf { it.replyId == reply.id }?.throughParts ?: 0
        return complete.dropLast(history.state.policy.keepRecentAgentSteps.coerceAtLeast(1))
            .takeWhile { group -> group.none { it.hard } }
            .mapNotNull { group ->
                val last = group.last()
                val tool = last.part as UIMessagePart.Tool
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

    fun turnEnd(relax: Boolean): Int {
        val stop = (0 until current).firstOrNull { i ->
            messages[i].id in kept || !relax && messages[i].id in recent
        } ?: current
        return ContextPlanner.compactableCount(messages, messages.size - stop)
    }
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
    val estimatedNetTokens: Long = 0,
)

private data class TurnCut(val cursor: Int, val size: Int, val tokens: Long, val bytes: Long)

/** Progress over whole turns is independent of the sparse list of parts actually replaced. */
internal suspend fun ContextHistory.handoffPlan(
    window: ProtectionWindow,
    explicit: Boolean = false,
    relax: Boolean = false,
    budget: HandoffBudget = HandoffBudget(),
    instructions: String = "",
): HandoffPlan? {
    // This receiver is the measured candidate. The compressor sees evidence *before* this pass's trims.
    val evidence = window.history
    val normalEnd = window.turnEnd(false)
    // An explicit request can use the last complete turn if there is no older live turn. Not the live tail.
    val relaxTurns = relax || explicit && modelBranch.take(normalEnd).none { position(it) >= start }
    val end = if (relaxTurns) window.turnEnd(true) else normalEnd
    val slices = mutableListOf<CoveredSlice>()
    val source = mutableListOf<UIMessage>()
    val cuts = mutableListOf<TurnCut>()
    var tokens = 0L
    var bytes = 0L
    suspend fun select(message: UIMessage, limit: Int = message.parts.size) {
        val group = units(message.id).take(limit).filterNot { it.covered }
        val available = group.filterNot {
            it.hard || window.material(it) == MaterialUse.ACTIVE && (!relax || it.part.isAttachmentPart()) ||
                it.messageId in window.kept ||
                !relax && it.batch in window.batches
        }
        if (available.isEmpty()) return
        // Never split a signed replay, incomplete execution, trailing protocol parts, or a multi-call group containing a decision.
        val locked = (group - available.toSet()).mapNotNull { it.batch }.toSet()
        if (available.size != group.size && group.any { !it.part.metadata.isNullOrEmpty() ||
                it.part.incomplete ||
                it.part is UIMessagePart.Reasoning || it.part is UIMessagePart.Tool &&
                it.part.followingPartCount > 0 }) return
        val selected = available.filterNot { it.batch in locked }.mapTo(linkedSetOf()) { it.index }
        if (selected.isEmpty()) return
        val part = evidence.project(message) { it.index in selected } ?: return
        if (part.parts.all { it is UIMessagePart.Reasoning }) return
        // Trim flags are not the payload. Count only visible content and do not credit a retained
        // message's envelope or the interruption note added specifically for the summarizer.
        val counted = if (this == evidence) part else project(message) { it.index in selected } ?: return
        val visible = listOf(counted).requestHistory().expandNotices().payloads(budget.provider, budget.pdf)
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
    // Reconsider past exceptions only after their protection has actually been removed.
    for (i in 0 until end) {
        select(modelBranch[i])
        val next = modelBranch.getOrNull(i + 1)
        val boundary = next?.let { position(it) } ?: branch.size
        if (boundary >= start && (i + 1 == end || next?.role == MessageRole.USER)) {
            if (slices.isNotEmpty()) {
                cuts += TurnCut(boundary, slices.size, tokens, bytes)
                if (tokens >= budget.needTokens && bytes >= budget.needBytes) break
            }
        }
    }
    if (cuts.isNotEmpty()) {
        return budget.fit(cuts.size, manual = explicit) { index ->
            val cut = cuts[index]
            HandoffPlan(
                cut.cursor - start, null, slices.take(cut.size), ContextProjection(checkpoint, source.take(cut.size)),
                cut.tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), cut.bytes, instructions,
            )
        }
    }
    if (window.kept.isNotEmpty() || window.turnEnd(true) < window.current) return null
    val prefixes = ContextPlanner.completedPrefixes(evidence)
    if (prefixes.isEmpty()) return null
    val user = modelBranch[window.current]
    val question = evidence.project(user) { true } ?: return null
    val cursor = position(user)
    if (cursor < start) return null
    val batchPrompt = "Summarize completed tool batches only. The current task continues." +
        if (instructions.isBlank()) "" else "\n$instructions"
    return budget.fit(prefixes.size, manual = explicit) { index ->
        val batch = prefixes[index]
        source.clear()
        slices.clear()
        tokens = 0L
        bytes = 0L
        select(modelBranch.last(), batch.throughParts)
        // No sparse cuts inside a live reply: a protected part also protects its protocol group.
        if (slices.isEmpty() || slices.single().parts.size != units(batch.replyId).take(batch.throughParts).count { !it.covered }) {
            return@fit null
        }
        // The question provides context for the summary but stays live in the chat.
        val projection = ContextProjection(checkpoint, listOf(question) + source)
        HandoffPlan(cursor - start, batch, slices.toList(), projection,
            tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), bytes, batchPrompt)
    }
}
