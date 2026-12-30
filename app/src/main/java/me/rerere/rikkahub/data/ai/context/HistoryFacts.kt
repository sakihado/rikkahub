package me.rerere.rikkahub.data.ai.context

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.executionSegmentAt
import me.rerere.ai.util.foldableBatches
import me.rerere.ai.util.isOmitted
import me.rerere.ai.util.hasLocalTimeline
import me.rerere.ai.util.localPrefixLimit
import me.rerere.ai.util.canReferenceServer
import me.rerere.rikkahub.data.model.ContextSource

/** Derived from the authorized branch, not the transcript, a pending input or an estimated budget. */
internal class HistoryFacts(private val history: ContextHistory) {
    private val messages = history.modelBranch
    val current = messages.questionStart
    val question = messages.getOrNull(current)?.takeIf { it.startsTurn }?.id
    val personal = messages.lastOrNull { it.personalInput }?.id
    val inputs = messages.drop(current).filter { it.role == MessageRole.USER && !it.isNoticeOnly && !it.isSynthetic }.mapTo(mutableSetOf()) { it.id }
    val groups by lazy { history.units.filter { it.batch != null }.groupBy { checkNotNull(it.batch) } }
    private val locked by lazy { groups.filterValues { units -> units.any { it.hard } }.keys }
    private val uncertain by lazy {
        messages.filterIndexed { index, message ->
            val live = message.stopReason == AssistantStopReason.RUNNING || message.stopReason == AssistantStopReason.AWAITING_APPROVAL
            when {
                message.hasUncommittedParts || live && message.committedPartCount == null -> true
                message.hasLocalTimeline() -> false
                else -> live || index > current || message.getTools().any { it.stepIndex != null || it.incomplete }
            }
        }.mapTo(mutableSetOf()) { it.id }
    }
    // A legacy or server result is not evidence of a completed agent step.
    val timeline by lazy {
        groups.filter { (key, units) ->
            key.step != null && key.messageId !in uncertain && units.none { it.part.lacksFinalResult }
        }.keys.toList()
    }
    val latest get() = timeline.lastOrNull()?.takeIf { it.messageId == messages.lastOrNull()?.id }
    fun recent(keep: Int) = timeline.takeLast(keep.coerceAtLeast(1)).toSet()
    val recent by lazy { recent(history.state.policy.keepRecentAgentSteps) }
    private val signals by lazy { history.useSignals(recent) }
    fun signals(batches: Set<BatchKey>) = if (batches == recent) signals else history.useSignals(batches)
    val inferredActive get() = signals.values.count { InformationPolicy.AGENT.assess(it - UseSignal.EXPLICIT) == MaterialUse.ACTIVE }

    val running = lazy {
        timeline.takeLast(2).takeLastWhile {
            history.byId[it.messageId]?.answerOrInput == history.byId[latest?.messageId]?.answerOrInput
        }.map { key ->
            groups.getValue(key).sumOf {
                if (it.covered || it.representation == Representation.REFERENCE) 0L else it.tokens.toLong()
            }
        }
    }

    fun batchSafe(unit: ContextUnit) = unit.messageId !in uncertain && unit.batch !in locked

    fun trimAllowed(unit: ContextUnit) = unit.canTrim && !history.excluded(unit.messageId) &&
        history.limits[unit.messageId]?.trim != false && batchSafe(unit)

    /** Preserve the recorded anchor even if the current question has changed. */
    fun anchor(unit: ContextUnit): Pair<Uuid?, String?> {
        val row = history.byId.getValue(unit.messageId)
        return row.executionSegmentAt(unit.index)?.userAnchor to row.originalSite?.replayGroup
    }

    private val trims by lazy { history.state.trimmed.associateBy { it.messageId to it.partIndex } }
    private val foldable by lazy {
        messages.associate { row ->
            row.id to row.foldableBatches(row.id == messages.lastOrNull()?.id) { i ->
                val unit = history.units(row.id)[i]
                !unit.hard && !unit.covered && unit.part.recoverable
            }.flatMapTo(mutableSetOf()) { it }
        }
    }
    private val prefix by lazy { messages.associate { it.id to it.localPrefixLimit() } }
    fun fact(unit: ContextUnit, uses: Set<UseSignal> = signals[unit.key].orEmpty()): MaterialFact {
        val row = history.byId.getValue(unit.messageId)
        require(!history.excluded(row.id))
        val version = row.blockVersion(unit.index)
        val previous = trims[unit.key]?.takeIf {
            it.toolCallId == unit.part.callId && (it.version == version || it.version == null && row.originalSite == null)
        }
        val limits = history.limits[row.id]
        val protections = buildSet {
            addAll(unit.protections)
            if (unit.batch in locked) add(Protection.PARALLEL)
            if (unit.batch != null && row.id in uncertain) add(Protection.UNCERTAIN)
            if (unit.batch != null && limits?.trim == false || unit.part is UIMessagePart.Tool && unit.index >= prefix.getValue(row.id) ||
                unit.part is UIMessagePart.ServerTool && !row.canReferenceServer()) add(Protection.PROTOCOL)
        }
        val presentation = when {
            unit.withheld -> Presentation.WITHHELD
            unit.part.isOmitted() -> Presentation.OMITTED
            unit.covered -> Presentation.COVERED
            unit.representation == Representation.REFERENCE -> if (previous?.foldCall == true) Presentation.SHORT_RECORD else Presentation.RESULT_REFERENCE
            unit.representation == Representation.SUMMARY -> Presentation.SUMMARY
            unit.representation == Representation.PREVIEW -> Presentation.PREVIEW
            else -> Presentation.ORIGINAL
        }
        return MaterialFact(ContextSource(row.id, unit.index, version), unit.batch, protections, uses,
            presentation, !unit.withheld && unit.part.recoverable, previous, limits?.fold != false && unit.index in foldable.getValue(row.id),
            anchor(unit), (unit.part as? UIMessagePart.Tool)?.isLocallyOwned == true)
    }
}
