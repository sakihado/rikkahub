package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.agent.advanceQuestion
import me.rerere.ai.ui.ReplayQuestion
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.projectParts
import me.rerere.ai.util.isAttachmentPart
import me.rerere.ai.util.isOmitted
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.model.CompletedBatch
import me.rerere.rikkahub.data.model.CoveredSlice
import kotlin.uuid.Uuid

/** IDs are resolved against this request, not screen positions. A missing boundary never widens the range. */
sealed interface HandoffRange {
    data class Messages(val first: Uuid, val last: Uuid) : HandoffRange
    data class Phase(val endMessageId: Uuid) : HandoffRange
    data class Batches(val replyId: Uuid, val throughParts: Int) : HandoffRange
}

// An end_phase receipt can be followed by a parallel sibling. Only its own verified group
// may close the phase; never advance an already handed-off marker to the next group.
internal fun UIMessage.phaseCut(through: Int): Int? {
    val marker = parts.getOrNull(through - 1) as? UIMessagePart.Tool ?: return null
    val last = parts.indexOfLast { it is UIMessagePart.Tool && it.stepIndex == marker.stepIndex }
    return last + 1 + (parts[last] as UIMessagePart.Tool).followingPartCount
}

internal data class HandoffPlan(
    val count: Int,
    val batch: CompletedBatch?,
    val slices: List<CoveredSlice>,
    val projection: ContextProjection,
    val estimatedTokens: Int,
    val estimatedBytes: Long,
    val instructions: String,
    val offset: Int,
    val inputTokens: Int = 0,
    val estimatedNetTokens: Long = 0,
    val retained: List<CoveredSlice> = emptyList(),
)

private data class TurnCut(val cursor: Int, val size: Int, val messages: Int, val tokens: Long, val bytes: Long)

/** Progress over whole turns is independent of the sparse list of parts actually replaced. */
internal suspend fun ContextHistory.handoffPlan(
    window: ProtectionWindow,
    explicit: Boolean = false,
    relax: Boolean = false,
    budget: HandoffBudget = HandoffBudget(),
    instructions: String = "",
    range: HandoffRange? = null,
): HandoffPlan? {
    // Replacement and net gain belong to the measured local view. A retained question or
    // supplement can inform the handoff without contributing a single token of gain.
    val evidence = window.history
    val normalEnd = window.turnEnd(false)
    val safeEnd = window.turnEnd(true)
    val relaxTurns = relax || explicit && modelBranch.take(normalEnd).none { message ->
        units(message.id).any { !it.covered && !it.hard }
    }
    var begin = 0
    var end = minOf(if (relaxTurns) safeEnd else normalEnd, window.manual?.beforeIndex ?: Int.MAX_VALUE)
    // Closed phases snap to the end of the corresponding answer. In a live answer we can only
    // advance to the end of a verified batch, never to an individual parallel tool result.
    val boundaries = work.boundaries
    var liveThrough: Int? = null
    when (range) {
        is HandoffRange.Messages -> {
            begin = modelBranch.indexOfFirst { it.id == range.first }
            end = modelBranch.indexOfFirst { it.id == range.last } + 1
            if (begin < 0 || end <= begin || end > safeEnd) return null
        }
        is HandoffRange.Phase -> {
            if (range.endMessageId !in work.addressablePhases) return null
            val anchor = modelBranch.indexOfFirst { it.id == range.endMessageId }
            if (anchor < 0) return null
            if (anchor >= window.current) {
                liveThrough = work.phaseEnds.first { it.branch.last() == range.endMessageId }.throughParts
                end = 0
            } else {
                begin = modelBranch.take(anchor).indexOfLast { it.id in boundaries } + 1
                end = anchor + 1
                if (end > safeEnd) return null
            }
        }
        is HandoffRange.Batches -> end = 0
        null -> Unit
    }
    val slices = mutableListOf<CoveredSlice>()
    val source = mutableListOf<UIMessage>()
    val cuts = mutableListOf<TurnCut>()
    // Selection prices a slice of the chat, not an isolated request without its question.
    val preceding = mutableMapOf<Uuid, ReplayQuestion?>()
    var previousUser: ReplayQuestion? = null
    for (activeMessage in active) {
        preceding[activeMessage.id] = previousUser
        previousUser = activeMessage.advanceQuestion(previousUser)
    }
    var tokens = 0L
    var bytes = 0L
    suspend fun select(message: UIMessage, range: List<ContextUnit> = units(message.id)) {
        // A shared locator is not one short record per source. Do not re-expand it
        // into a paid request or sell the same saving again for each response.
        if (message.id in indexedRows) return
        val group = range.filterNot { it.covered }
        val available = group.filterNot {
            it.part is UIMessagePart.Text && it.representation == Representation.REFERENCE ||
                it.hard || !window.allows(it) || window.protectsActive(it) && !relax ||
                window.resources.directed && message.id in window.recent ||
                it.part.isAttachmentPart() && !it.part.isOmitted() ||
                !relax && it.batch in window.batches
        }
        if (available.isEmpty()) return
        // Never split a signed replay, incomplete execution, trailing protocol parts, or a multi-call group containing a decision.
        val locked = (group - available.toSet()).mapNotNull { it.batch }.toSet()
        if (available.size != group.size && group.any { it.part is UIMessagePart.ServerTool }) return
        if (available.size != group.size && group.any { !it.part.metadata.isNullOrEmpty() ||
                it.part.incomplete ||
                it.part is UIMessagePart.Reasoning || it.part is UIMessagePart.Tool &&
                it.part.followingPartCount > 0 }) return
        val selected = available.filterNot { it.batch in locked }.mapTo(linkedSetOf()) { it.index }
        if (selected.isEmpty()) return
        // Trim flags are not the payload. Count only visible content and do not credit a retained
        // message's envelope or the interruption note added specifically for the summarizer.
        val counted = project(message) { it.index in selected } ?: return
        if (counted.parts.all { it is UIMessagePart.Reasoning }) return
        // A complete folded operation or redundant result already has facts and a locator.
        // Other newly referenced results can still be needed to establish what happened.
        val keepResults = if (this === evidence) emptySet() else group.mapNotNullTo(mutableSetOf()) { unit ->
            unit.index.takeIf { it in selected && unit.representation == Representation.REFERENCE && !unit.folded &&
                !window.redundant(unit.batch) && evidence.units(message.id)[it].representation != Representation.REFERENCE }
        }
        val part = if (keepResults.isEmpty()) counted else project(message, keepResults) { it.index in selected } ?: return
        val slice = listOf(counted).requestHistory().expandNotices()
        val sharedFrame = message.originalSite != null && message.role == MessageRole.ASSISTANT &&
            active.any { it.id != message.id && it.answerOrInput == message.answerOrInput && it.role == MessageRole.ASSISTANT }
        val partial = sharedFrame || selected.size < units(message.id).count { !it.covered }
        val measured = budget.meter.measureSlice(slice, budget.replay, preceding[message.id], partial, budget.needBytes > 0) ?: return
        tokens += measured.tokens
        bytes += measured.bytes
        source += if (part.stopReason in TERMINAL_INTERRUPTED_STOPS) {
            part.projectParts(part.parts + UIMessagePart.Text(
                "[Note: Assistant response ended early (${part.stopReason}); do not treat unfinished statements as completed.]",
            )) { it.takeIf(part.parts.indices::contains) }
        } else {
            part
        }
        slices += CoveredSlice(message.id, selected.toList())
    }
    // Reconsider past exceptions only after their protection has actually been removed. A middle
    // selection is not a prefix. Never use its end as a lower bound for the next selection.
    var offset = if (end > begin) position(modelBranch[begin]) else 0
    for (i in begin until end) {
        val message = modelBranch[i]
        // Even a completed answer may have changed direction mid-investigation. The input
        // stays verbatim at its original position. It is evidence, never a paid saving.
        if (message.originalSite?.supplement == true) {
            project(message) { true }?.let(source::add)
        } else select(message)
        val next = modelBranch.getOrNull(i + 1)
        val boundary = if (range != null && i + 1 == end) position(message) + 1 else next?.let(::position) ?: branch.size
        if (i + 1 == end || range == null && (message.id in boundaries || next?.startsTurn == true)) {
            if (slices.isEmpty()) {
                if (range == null) offset = boundary
                source.clear()
                continue
            }
            if (message.id in boundaries && !explicit && range == null && !budget.considerPhase(tokens, bytes)) {
                // Keep this small phase verbatim and consider the next independently. Never merge
                // across the boundary or reinterpret a caller-specified range.
                cuts.clear()
                slices.clear()
                source.clear()
                tokens = 0L
                bytes = 0L
                offset = boundary
                continue
            }
            cuts += TurnCut(boundary, slices.size, source.size, tokens, bytes)
            if (message.id in boundaries || budget.sufficient(tokens, bytes)) break
        }
    }
    if (cuts.isNotEmpty()) {
        return budget.fit(cuts.size, manual = explicit) { index ->
            val cut = cuts[index]
            val messages = source.take(cut.messages)
            HandoffPlan(
                cut.cursor - offset, null, slices.take(cut.size), ContextProjection(null, messages),
                cut.tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), cut.bytes, instructions, offset,
                retained = messages.filter { it.originalSite?.supplement == true }.map { row ->
                    CoveredSlice(row.id, units(row.id).filterNot { it.covered }.map { it.index })
                },
            )
        }
    }
    if (range is HandoffRange.Messages || range is HandoffRange.Phase && liveThrough == null) return null
    val rangeEnd = when (range) {
        is HandoffRange.Phase -> range.endMessageId
        is HandoffRange.Batches -> range.replyId
        else -> null
    }
    val verified = ContextPlanner.completedPrefixes(evidence, rangeEnd, window.keepSteps)
    val first = verified.firstOrNull() ?: return null
    val user = byId.getValue(first.userId)
    val reply = byId.getValue(first.replyId)
    val live = reply.answerOrInput == modelBranch.last().answerOrInput
    if (reply.id in window.kept || live && safeEnd < window.current ||
        !live && modelBranch.indexOf(reply) >= safeEnd) return null
    val prefixes = when (range) {
        is HandoffRange.Batches -> verified.filter { it.throughParts == range.throughParts }
        is HandoffRange.Phase -> {
            if (range.endMessageId != reply.id) return null
            val cut = reply.phaseCut(checkNotNull(liveThrough)) ?: return null
            verified.filter { it.throughParts == cut }
        }
        else -> {
            val limit = work.phaseEnds.firstOrNull { it.branch.last() == reply.id && it.throughParts > 0 &&
                units(reply.id).getOrNull(it.throughParts - 1)?.covered == false }?.let { reply.phaseCut(it.throughParts) }
            if (limit == null) verified else verified.takeWhile { it.throughParts <= limit }
        }
    }
    if (prefixes.isEmpty()) return null
    val question = evidence.project(user) { true } ?: return null
    val cursor = position(user)
    val batchPrompt = "Summarize completed tool batches only. Keep the question as read-only context." +
        if (instructions.isBlank()) "" else "\n$instructions"
    return budget.fit(prefixes.size, manual = explicit) { index ->
        val batch = prefixes[index]
        source.clear()
        slices.clear()
        tokens = 0L
        bytes = 0L
        if (reply.originalSite != null) {
            // Keep all personal inputs read-only, at the position where they first took effect.
            // The cut, not the current end of the answer, bounds what the summarizer can see.
            source += question
            for (row in evidence.batchRows(batch)) {
                if (row.originalSite?.supplement == true) {
                    source += evidence.project(row) { true } ?: return@fit null
                    continue
                }
                val open = units(row.id).count { !it.covered }
                if (open == 0) continue
                select(row)
                if (slices.lastOrNull()?.messageId != row.id || slices.last().parts.size != open) return@fit null
            }
            if (slices.lastOrNull()?.messageId != batch.replyId) return@fit null
            return@fit HandoffPlan(0, batch, slices.toList(), ContextProjection(null, source.toList()),
                tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), bytes, batchPrompt, cursor)
        }
        // Start a contiguous range after the last closed step, including all its siblings
        // and protocol tail. Never claim its evidence or count it as a saving.
        val prefix = units(batch.replyId).subList(0, batch.throughParts)
        val retired = prefix.indexOfLast { it.part.retiredCall }
        val from = if (retired == -1) 0 else reply.phaseCut(retired + 1) ?: return@fit null
        val range = prefix.subList(from, prefix.size)
        select(reply, range)
        // No sparse cuts inside a live range: a protected part also protects its protocol group.
        if (slices.isEmpty() || slices.single().parts.size != range.count { !it.covered }) {
            return@fit null
        }
        // The question provides context for the summary but stays live in the chat.
        val projection = ContextProjection(null, listOf(question) + source)
        HandoffPlan(0, batch, slices.toList(), projection,
            tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), bytes, batchPrompt, cursor)
    }
}
