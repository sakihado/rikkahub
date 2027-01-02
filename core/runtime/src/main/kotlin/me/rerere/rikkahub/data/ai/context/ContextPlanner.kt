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
        }.groupBy { window.history.units(it.messageId)[it.partIndex].batch }.values.toList()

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
        val protected = if (index == messages.lastIndex) history.facts.recent(keepSteps) else emptySet()
        return buildList {
            var blocked = false
            for (group in finished) {
                if (group.any { it.part.retiredCall }) {
                    blocked = false
                    continue
                }
                if (group.first().batch in protected) break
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
        val protected = if (rows.last() == history.modelBranch.last()) history.facts.recent(keepSteps) else emptySet()
        return batches.takeWhile { row -> history.units(row.id).none { it.batch in protected } }.mapNotNull { row ->
            val tools = row.getTools()
            if (tools.any { !it.isLocallyOwned || it.lacksFinalResult } ||
                history.limits[row.id]?.cut == false || !row.hasLocalTimeline() ||
                row.localPrefixLimit() < row.parts.size || history.units(row.id).none { !it.covered }) return@mapNotNull null
            CompletedBatch(question, row.id, row.parts.size, tools.last().toolCallId)
        }
    }

    fun completedPrefix(history: ContextHistory): CompletedBatch? = completedPrefixes(history).lastOrNull()

    /** A manual tail is a lower bound. Never leave a reply detached from its request. */
    fun compactableCount(messages: List<UIMessage>, keep: Int, regenerating: Uuid? = null): Int {
        var cut = (messages.size - keep.coerceAtLeast(0)).coerceAtLeast(0)
        val lastUser = messages.indexOfLast { it.startsTurn }
        val open = messages.withIndex().indexOfFirst { (index, message) ->
            val inLatestTurn = lastUser < 0 || index >= lastUser
            // Settlement is historical. A superseded v2 stop cannot own a later question;
            // the unresolved operation itself stays hard evidence (including UNKNOWN).
            val mayOwnExecution = inLatestTurn || message.originalSite?.stepId == null || message.answerOrInput == regenerating
            message.stopReason == AssistantStopReason.RUNNING ||
                mayOwnExecution && message.stopReason == AssistantStopReason.AWAITING_APPROVAL ||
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
    budget: RequestBudget,
    keep: Int = 0,
    rejected: Boolean = false,
    options: MaintenanceOptions? = null,
    val information: InformationPolicy = InformationPolicy.AGENT,
    val resources: ResourceSnapshot = history.resources(budget, SelectionMode.AUTOMATIC, options, rejected),
    val limits: SelectionTargets = WorkloadPolicy.targets(resources),
) {
    private val policy = history.state.policy
    val before = budget.inputTokens
    val keepSteps = if (options?.intent?.directed == true) {
        maxOf(options.keepSteps ?: 0, policy.keepRecentAgentSteps)
    } else options?.keepSteps ?: policy.keepRecentAgentSteps
    val manual = options?.let { ManualSelection(history, it, keepSteps) }
    // Scope bounds the search, not consent to remove recent prose. Explicit minima still win.
    private val directed = options?.intent?.directed == true
    private val turns = when {
        !directed -> options?.keepTurns ?: if (options != null && options.scope != MaintenanceScope.AUTO) 0 else null
        options?.includeRecent == true -> options.keepTurns ?: 0
        else -> null
    }
    private val minimumTurns = options?.keepTurns ?: 0
    private val heldTurns = mutableSetOf<Uuid>()
    private val protectActive = options?.protectActive != false
    private val extra = options?.protect.orEmpty().flatMapTo(mutableSetOf()) { history.cards[it]?.ids ?: listOf(it) }
    val high = resources.high
    val requested = resources.requested
    val target = limits.target
    val recentBudget = limits.recentBudget

    private val messages = history.modelBranch
    private val facts = history.facts
    val current = facts.current
    val kept = if (keep > 0) history.active.takeLast(keep).mapTo(mutableSetOf()) { it.id } else emptySet()
    private val groups = facts.groups
    val batches = facts.recent(keepSteps)
    val latest = facts.latest
    private val observedSignals = lazy { facts.signals(batches) }
    private val signals by observedSignals
    val evaluatedSignals get() = if (observedSignals.isInitialized()) signals else emptyMap()
    private val materials by lazy { signals.mapValues { information.assess(it.value) } }
    fun material(unit: ContextUnit) = materials[unit.key] ?: information.assess(emptySet())
    fun fact(unit: ContextUnit) = facts.fact(unit, signals[unit.key].orEmpty())
    private val explicit by lazy {
        groups.filterValues { units -> units.any { UseSignal.EXPLICIT in signals[it.key].orEmpty() } }.keys
    }
    fun activated(batch: BatchKey?) = batch in explicit
    fun working(batch: BatchKey?) = batch in active || batch in batches
    private val active by lazy {
        if (!protectActive) return@lazy emptySet()
        groups.filterValues { units -> units.any { material(it) == MaterialUse.ACTIVE } }.keys
    }

    fun redundant(batch: BatchKey?) = facts.evidence[batch]?.let { items ->
        items.isNotEmpty() && items.all { it.covered || it.folded || information.redundant(material(it)) }
    } == true

    // Only a fully processed, independently recoverable business batch can leave the
    // adaptive reference period early. Never shorten a handoff cut or a manual hold.
    private fun finished(batch: BatchKey?): Boolean {
        if (!resources.automatic || keepSteps != 0 || batch == facts.timeline.lastOrNull()) return false
        val items = facts.evidence[batch] ?: return false
        return items.isNotEmpty() && items.all { unit ->
            unit.part.recoverable && !unit.hard && UseSignal.PROCESSED in signals[unit.key].orEmpty()
        }
    }

    private val moving = options?.moveCompleted == true
    private val includeActivated = options?.includeActivated == true
    fun soft(batch: BatchKey?): Boolean {
        if (moving) return keepSteps > 0 && batch in batches || !includeActivated && activated(batch)
        return batch in active || directed && activated(batch) || batch in batches && !finished(batch)
    }

    fun protected(id: Uuid) = id in kept || id in extra || id in heldTurns

    fun allows(unit: ContextUnit) = !protected(unit.messageId) && manual?.includes(unit) != false

    fun protectsActive(unit: ContextUnit) = protectActive && (material(unit) == MaterialUse.ACTIVE ||
        directed && UseSignal.EXPLICIT in signals[unit.key].orEmpty())

    // The stable preview category describes a range/batch hold, not the target meter's veto.
    // The actual trim offers already passed facts.trimAllowed and protocol measurement.
    fun permitsTrim(unit: ContextUnit, relax: Boolean = false) = facts.trimAllowed(unit) && allows(unit) &&
        (relax || unit.batch !in active)

    var recentTokens = 0
        private set
    val recent = buildSet<Uuid> {
        if (turns == 0) return@buildSet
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
            if (turns?.let { count >= it } ?: (count >= minimumTurns &&
                    !information.retainRecent(count, recentTokens, tokens, recentBudget))) break
            if (count < minimumTurns) heldTurns.addAll(turn.map { it.id })
            count++
            recentTokens += tokens
            addAll(turn.map { it.id })
        }
    }

    fun turnEnd(relax: Boolean): Int {
        val stop = (0 until current).firstOrNull { i ->
            messages[i].id in kept || !relax && messages[i].id in recent
        } ?: current
        return ContextPlanner.compactableCount(messages, messages.size - stop, history.state.regeneratingReplyId)
    }
}
