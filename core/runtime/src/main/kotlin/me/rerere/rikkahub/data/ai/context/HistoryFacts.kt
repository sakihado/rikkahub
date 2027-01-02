package me.rerere.rikkahub.data.ai.context

import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.executionSegmentAt
import me.rerere.ai.util.RequestFiles
import me.rerere.ai.util.canReferenceServer
import me.rerere.ai.util.foldableBatches
import me.rerere.ai.util.hasLocalTimeline
import me.rerere.ai.util.isAttachmentPart
import me.rerere.ai.util.isDerivedReceipt
import me.rerere.ai.util.isOmitted
import me.rerere.ai.util.localResultLimit
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.tools.isSessionTool
import me.rerere.rikkahub.data.model.ContextSource
import me.rerere.rikkahub.data.model.hasAttachmentOriginal
import me.rerere.rikkahub.utils.JsonInstant

/** Derived from the authorized branch, not the transcript, a pending input or an estimated budget. */
internal class HistoryFacts(private val history: ContextHistory) {
    private val messages = history.modelBranch
    val current = messages.questionStart
    val question = messages.getOrNull(current)?.takeIf { it.startsTurn }?.id
    val personal = messages.lastOrNull { it.personalInput }?.id
    val inputs = messages.drop(current).filter { it.role == MessageRole.USER && !it.isNoticeOnly && !it.isSynthetic }.mapTo(mutableSetOf()) { it.id }
    val groups by lazy { history.units.filter { it.batch != null }.groupBy { checkNotNull(it.batch) } }
    // A receipt participates in protocol, locking and completion, but is not evidence
    // the agent can mark, fold or recover. Never use this subset for a cut or grant.
    val evidence by lazy { groups.mapValues { (_, units) -> units.filterNot { it.part.isDerivedReceipt } } }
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
    // Keep the protocol timeline intact. Only complete, substantive local batches age the working set.
    private val completed by lazy {
        groups.filter { (key, units) ->
            key.step != null && key.messageId !in uncertain && units.none { it.part.lacksFinalResult || it.withheld }
        }
    }
    private val business by lazy {
        completed.mapValues { (_, units) -> units.filter { (it.part as? UIMessagePart.Tool)?.business == true } }
            .filterValues { it.isNotEmpty() }
    }
    val timeline by lazy { business.keys.toList() }
    val latest get() = timeline.lastOrNull()?.takeIf {
        history.byId.getValue(it.messageId).answerOrInput == messages.lastOrNull()?.answerOrInput
    }
    fun recent(keep: Int): Set<BatchKey> {
        if (keep != 0) return timeline.takeLast(keep.coerceAtLeast(1)).toSet()
        return adaptiveBatches(timeline, history.state.policy) { key ->
            evidence.getValue(key).all { unit ->
                val part = unit.part as UIMessagePart.Tool
                part.recoverable && part.output.all { it is UIMessagePart.Text }
            }
        }
    }

    /** A mixed batch records only what preceded it, regardless of where the note sits among siblings. */
    val remindProgress by lazy {
        // Runtime notices may follow the last call within the same immutable answer.
        // Do not look through a new input, another answer, or a control-only response.
        val tail = messages.lastOrNull { !it.isNoticeOnly || it.originalSite?.questionId == null } ?: return@lazy false
        if (tail.role != MessageRole.ASSISTANT || tail.parts.none { it is UIMessagePart.Tool }) return@lazy false
        val last = completed.keys.lastOrNull() ?: return@lazy false
        if (last != latest || last.messageId != tail.id) return@lazy false
        val reset = history.work.progressAt
        val marker = reset?.let { history.units(it.branch.last()).getOrNull(it.throughParts - 1)?.batch }
        var count = 0
        for (key in timeline.asReversed()) {
            val units = business.getValue(key)
            if (reset != null) {
                val index = history.position(history.byId.getValue(key.messageId))
                if (index < reset.branch.lastIndex || index == reset.branch.lastIndex &&
                    (key == marker && reset.patch.endPhase || key != marker && units.last().index < reset.throughParts)) break
            }
            if (units.any { it.exploration }) count++ else if (key == last) return@lazy false
        }
        progressReminderDue(count)
    }

    /** Called only for a due reminder, on the chosen view. Keep identifiers out of ordinary tool payloads. */
    fun progressHint(): String = buildString {
        append(PROGRESS_HINT)
        var listed = 0
        for (key in timeline.takeLast(3).asReversed()) {
            val row = history.byId.getValue(key.messageId)
            if (row.isSynthetic || row.role != MessageRole.ASSISTANT) continue
            val calls = groups.getValue(key)
            for (slot in calls.indices.reversed()) {
                val unit = calls[slot]
                val tool = unit.part as? UIMessagePart.Tool ?: continue
                if (!tool.business || !unit.exploration || !unit.canTrim || unit.representation == Representation.REFERENCE) continue
                // Legacy aliases lack a block coordinate. Do not suggest a ref that would
                // make the entire processed batch ambiguous. The tool rechecks on use.
                if (row.originalSite == null && row.parts.count { it == tool } != 1) continue
                val ref = row.historyRef(unit.index)
                if (ref in history.work.active || ref in history.work.processed) continue
                // Never elevate arbitrary commands, paths or output to a request note.
                val name = tool.toolName.takeIf { hintToolName.matches(it) } ?: "tool"
                if (listed == 0) append("\nRecent refs (newest first; step.slot tool ~tokens):")
                append("\n${key.step}.${slot + 1} $name ~${unit.tokens} $ref")
                if (++listed == 3) return@buildString
            }
        }
    }

    val recent by lazy { recent(history.state.policy.keepRecentAgentSteps) }
    private val signals by lazy { history.useSignals(recent) }
    fun signals(batches: Set<BatchKey>) = if (batches == recent) signals else history.useSignals(batches)
    fun hasRedundancy(policy: InformationPolicy) = signals.values.any { policy.redundant(policy.assess(it)) }
    fun inferredActive(information: InformationPolicy) = signals.values.count { information.assess(it - UseSignal.EXPLICIT) == MaterialUse.ACTIVE }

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

    fun trimAllowed(unit: ContextUnit, compact: Boolean = false) =
        (unit.canTrim || compact && unit.folded) && !history.excluded(unit.messageId) &&
            history.limits[unit.messageId]?.trim != false && batchSafe(unit)

    /** Preserve the recorded anchor even if the current question has changed. */
    fun anchor(unit: ContextUnit): Pair<Uuid?, String?> {
        val row = history.byId.getValue(unit.messageId)
        return row.executionSegmentAt(unit.index)?.userAnchor to row.originalSite?.replayGroup
    }

    private val local by lazy { EffectiveTools(history, null) }
    private val originals by lazy { history.original.associateBy { it.id } }
    private val foldable by lazy {
        messages.associate { row ->
            row.id to row.foldableBatches(row.id == messages.lastOrNull()?.id) { i ->
                val unit = history.units(row.id)[i]
                !unit.hard && !unit.covered && unit.part.recoverable
            }.flatMapTo(mutableSetOf()) { it }
        }
    }
    fun canFold(unit: ContextUnit) = history.limits[unit.messageId]?.fold != false &&
        unit.index in foldable.getValue(unit.messageId)

    /** Explain a passive change to a saved choice separately from restoreActive. */
    fun fallback(unit: ContextUnit): String? {
        val intent = unit.intent ?: return null
        if (unit.withheld || unit.pinned || unit.temporary || unit.covered) return null
        return when {
            unit.representation != Representation.REFERENCE -> "PROTOCOL"
            intent.foldCall && !unit.folded -> if (canFold(unit) || unit.batch in locked) "GROUP" else "PROTOCOL"
            intent.indexed && unit.messageId !in history.indexedRows -> "INDEX"
            else -> null
        }
    }

    private val prefix by lazy { messages.associate { it.id to it.localResultLimit() } }
    fun fact(
        unit: ContextUnit, uses: Set<UseSignal> = signals[unit.key].orEmpty(),
        tools: EffectiveTools = local, files: RequestFiles = RequestFiles.NONE,
    ): MaterialFact {
        val row = history.byId.getValue(unit.messageId)
        require(!history.excluded(row.id))
        val version = originals.getValue(row.id).blockVersion(unit.index)
        val previous = unit.intent?.takeIf { it.version == version || it.version == null && row.originalSite == null }
        val limits = history.limits[row.id]
        val protections = buildSet {
            addAll(unit.protections)
            if (unit.batch in locked) add(Protection.PARALLEL)
            if (unit.batch != null && row.id in uncertain) add(Protection.UNCERTAIN)
            if (unit.batch != null && limits?.trim == false || unit.part is UIMessagePart.Tool && unit.index >= prefix.getValue(row.id) ||
                unit.part is UIMessagePart.ServerTool && !row.canReferenceServer()) add(Protection.PROTOCOL)
        }
        val tool = if (unit.batch == null || unit.covered || unit.withheld) null else tools[unit]
        val presentation = when {
            unit.withheld -> Presentation.WITHHELD
            unit.covered -> Presentation.COVERED
            unit.part.isOmitted() -> Presentation.OMITTED
            unit.batch != null -> tool?.presentation ?: Presentation.ABSENT
            unit.representation == Representation.REFERENCE -> Presentation.DECISION_REFERENCE
            unit.representation == Representation.SUMMARY -> Presentation.SUMMARY
            else -> Presentation.ORIGINAL
        }
        val recoverable = !unit.withheld && when (val part = unit.part) {
            is UIMessagePart.Tool -> part.isLocallyOwned && !part.isDerivedReceipt && !part.lacksFinalResult &&
                part.output.all { it is UIMessagePart.Text }
            is UIMessagePart.ServerTool -> part.isFinished
            is UIMessagePart.Text -> true
            else -> part.isAttachmentPart() && part.hasAttachmentOriginal(files)
        }
        return MaterialFact(ContextSource(row.id, unit.index, version), unit.batch, protections, uses,
            presentation, recoverable, previous, protections.isEmpty() && unit.canTrim && canFold(unit), anchor(unit),
            tool?.arguments == true, tool?.result == true, tool?.evidence == true)
    }
}

private val UIMessagePart.Tool.business: Boolean get() {
    if (!isLocallyOwned || isSessionTool) return false
    if (toolName != "workspace_shell_output") return true
    val text = (output.singleOrNull() as? UIMessagePart.Text)?.text ?: return false
    val result = runCatching { JsonInstant.parseToJsonElement(text) as? JsonObject }.getOrNull()
    return !(result?.get("output") == JsonPrimitive("") && result["skippedBytes"] == null)
}

private val hintToolName = Regex("[A-Za-z0-9_.-]{1,32}")

private val nonExploration = setOf(
    "workspace_edit_file", "workspace_write_file", "workspace_export_file", "workspace_shell_kill", "debug_action",
)

private val ContextUnit.exploration: Boolean get() {
    val tool = part as UIMessagePart.Tool
    if (tool.isDerivedReceipt || tool.decision || tool.toolName in nonExploration) return false
    return tool.output.any { it !is UIMessagePart.Text || it.text.isNotBlank() }
}
