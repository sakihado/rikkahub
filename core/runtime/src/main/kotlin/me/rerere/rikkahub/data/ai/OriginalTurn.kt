package me.rerere.rikkahub.data.ai

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.agent.OriginalCheckpoint
import me.rerere.ai.agent.StepInput
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkahub.data.ai.context.fingerprint
import me.rerere.ai.ui.projectParts
import me.rerere.rikkahub.data.model.AttemptFailure
import me.rerere.rikkahub.data.model.CallDispatch
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ExecutionEnd
import me.rerere.rikkahub.data.model.ExecutionStart
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.ModelResponse
import me.rerere.rikkahub.data.model.ModelStep
import me.rerere.rikkahub.data.model.RetiredCall
import me.rerere.rikkahub.data.model.addCandidate
import me.rerere.rikkahub.data.model.execution
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.model.settlement
import kotlin.uuid.Uuid

/** A capability to address one inbox, never authority to send or answer an approval. */
data class SupplementTarget(val nodeId: Uuid, val replyId: Uuid, val run: ExecutionStart)

/** Keep a constant-size branch binding, not a second transcript or a growing directory in each run. */
private fun Conversation.branchKey(position: Int): String = fingerprint(buildString {
    for (i in 0 until position) {
        val node = messageNodes[i]
        append(node.id).append(':').append(node.selectedId).append(';')
    }
})

fun Conversation.owns(target: SupplementTarget): Boolean {
    val index = target.run.position
    if (messageNodes.getOrNull(index)?.id != target.nodeId || config?.acp != null || target.run.conversationId != id ||
        target.replyId in contextState.excludedMessages) return false
    val current = messageNodes[index].selectedCandidate ?: return false
    return current.id == target.replyId && current.execution == target.run &&
        current.questionId !in contextState.excludedMessages &&
        current.questionId == messageNodes[index - 1].selectedId && branchKey(index) == target.run.branchKey
}

fun Conversation.changeCandidate(nodeId: Uuid, change: (HistoryCandidate) -> HistoryCandidate): Conversation {
    val nodes = messageNodes.toMutableList()
    val index = nodes.indexOfFirst { it.id == nodeId }
    val node = nodes[index]
    val candidates = checkNotNull(node.candidates).toMutableList()
    candidates[node.selectIndex] = change(candidates[node.selectIndex])
    nodes[index] = node.copy(candidates = candidates)
    return copy(messageNodes = nodes)
}

/** Only a same-target approval or deliberate pause may carry pending input across a new loop. */
fun Conversation.startOriginalTurn(
    nodeId: Uuid,
    continuedId: Uuid?,
    destination: ExecutionSource,
    approval: Boolean,
    breakpoint: Boolean,
): Pair<Conversation, SupplementTarget> {
    check(config?.acp == null)
    val position = messageNodes.indexOfFirst { it.id == nodeId }.let { if (it < 0) messageNodes.size else it }
    val run = ExecutionStart(id, destination, position, branchKey(position))
    val input = messageNodes[position - 1].selectedId
    val candidate = if (continuedId == null) {
        check(messageNodes[position - 1].selectedCandidate?.isAnswer == false)
        HistoryCandidate.answer(input).append(run)
    } else {
        val old = checkNotNull(messageNodes[position].selectedCandidate)
        val origin = checkNotNull(old.execution)
        check(old.id == continuedId && owns(SupplementTarget(nodeId, old.id, origin)))
        val same = origin.source.sameTarget(destination)
        val reason = old.settlement?.reason
        val approved = approval && reason == AssistantStopReason.AWAITING_APPROVAL && same && old.calls.values.none { it.isPending }
        check(approved || breakpoint && old.canResumeOriginal())
        val carry = approved || same && reason == AssistantStopReason.RUNNING
        val retire = old.calls.values.filter { it.open && !same || it.unknown && !it.retired }
        old.copy(
            originals = old.originals + retire.map { RetiredCall(it.declaration.id) } + run,
            pending = old.pending.map {
                if (it.returned) it else if (carry && it.executionId == origin.id) it.copy(executionId = run.id)
                else it.copy(returned = true)
            },
        )
    }
    val started = if (continuedId == null) addCandidate(nodeId, candidate) else changeCandidate(nodeId) { candidate }
    val target = SupplementTarget(nodeId, candidate.id, run)
    check(started.owns(target))
    val cursor = candidate.id.takeIf { started.messageNodes.last().id != nodeId }
    return started.copy(contextState = contextState.copy(regeneratingReplyId = cursor)) to target
}

fun HistoryCandidate.canResumeOriginal(): Boolean = when (settlement?.reason) {
    AssistantStopReason.AWAITING_APPROVAL -> calls.values.any { it.open }
    // shouldPause ends this run after the batch. A live or crashed run has no ExecutionEnd.
    AssistantStopReason.RUNNING -> calls.isNotEmpty() && calls.values.none { it.open || it.unknown && !it.retired }
    AssistantStopReason.ERROR, AssistantStopReason.CANCELLED, AssistantStopReason.STEP_LIMIT, AssistantStopReason.TRUNCATED ->
        settlement?.interruptedText == null && (calls.isNotEmpty() || originals.any { it is HistoryInput && it.origin == InputOrigin.Runtime })
    else -> false
}

/** A selection change may hide the old answer. Settle it by its original coordinates only. */
fun Conversation.detachOriginal(target: SupplementTarget): Conversation {
    val index = messageNodes.indexOfFirst { it.id == target.nodeId }
    val node = messageNodes.getOrNull(index) ?: return this
    val candidates = node.candidates?.toMutableList() ?: return this
    val slot = candidates.indexOfFirst { it.id == target.replyId }
    val old = candidates.getOrNull(slot) ?: return this
    if (old.execution != target.run || old.settlement != null) return this
    candidates[slot] = old.settle(AssistantStopReason.CANCELLED)
    return copy(messageNodes = messageNodes.toMutableList().also { it[index] = node.copy(candidates = candidates) })
}

fun HistoryCandidate.confirm(checkpoint: OriginalCheckpoint): HistoryCandidate {
    val selected = checkpoint.selected
    check(pending.filter { !it.returned }.take(selected.size) == selected) { "Supplement changed during preparation" }
    val facts = checkpoint.originals
    check(facts.filterIsInstance<HistoryInput>().filter { it.origin == InputOrigin.User } == selected.map { it.input })
    val run = checkNotNull(execution)
    check(settlement == null && selected.all { it.executionId == run.id })
    for (fact in facts) when (fact) {
        is CallDispatch -> check(calls.getValue(fact.callId).open)
        is LocalResult -> if (fact.outcome == LocalResult.Outcome.SUCCESS) {
            val call = calls.getValue(fact.callId)
            check(call.dispatch?.executionId == run.id || call.approval is ToolApprovalState.Answered)
        }
        is ModelStep -> check(calls.values.none { it.open || it.unknown && !it.retired })
        else -> Unit
    }
    return copy(originals = originals + facts, pending = pending - selected.toSet())
}

fun HistoryCandidate.settle(reason: AssistantStopReason, preview: UIMessage? = null): HistoryCandidate {
    val run = checkNotNull(execution)
    check(settlement == null)
    val waiting = reason == AssistantStopReason.AWAITING_APPROVAL || reason == AssistantStopReason.RUNNING
    val failure = originals.lastOrNull() as? AttemptFailure
    val interrupted = if ((reason == AssistantStopReason.CANCELLED || reason == AssistantStopReason.ERROR) &&
        failure?.progress == AttemptFailure.Progress.OUTPUT_RECEIVED && originals.none { it is ModelResponse }) {
        preview?.takeIf { it.id == id }?.parts?.filterIsInstance<UIMessagePart.Text>()
            ?.joinToString("") { it.text }?.takeIf { it.isNotBlank() }
    } else null
    return copy(
        originals = originals + ExecutionEnd(run.id, reason, interrupted),
        pending = if (waiting) pending else pending.map { it.copy(returned = true) },
    )
}

/** Select once, after the complete batch. Reprojection is pure; it never drains or re-reads the inbox. */
fun Conversation.selectStep(target: SupplementTarget): StepInput {
    check(owns(target))
    val nodes = messageNodes.take(target.run.position + 1)
    val reply = checkNotNull(nodes.last().selectedCandidate)
    check(reply.calls.values.none { it.open || it.unknown && !it.retired })
    val selected = reply.pending.filter { !it.returned && it.executionId == target.run.id }
    val insertions = nodes.mapNotNull { node ->
        val candidate = checkNotNull(node.selectedCandidate)
        if (!candidate.isAnswer || candidate.id in contextState.excludedMessages ||
            candidate.questionId in contextState.excludedMessages) return@mapNotNull null
        candidate.id to candidate.supplementsByResponse()
    }.toMap()
    return StepInput(nodes.map { it.currentMessage }, selected) { projected ->
        projected.flatMap { message ->
            val supplements = insertions[message.id]
            if (supplements == null) listOf(message) else message.withStepInputs(supplements)
        } + selected.map { it.input.asUserInput() }
    }
}

private fun HistoryInput.asUserInput() = UIMessage(id, MessageRole.USER, parts,
    createdAt = at.toLocalDateTime(TimeZone.currentSystemDefault()))

/** Narrow bridge for the current compiler. Insert after prior tool results, never into the opening question.
 * No uncertain or returned input enters the next run. H03 replaces the remaining aggregate projection. */
private fun HistoryCandidate.supplementsByResponse(): Map<Int, List<UIMessage>> {
    val inputs = originals.filterIsInstance<HistoryInput>().associateBy { it.id }
    val steps = originals.filterIsInstance<ModelStep>().associateBy { it.id }
    var position = 0
    val groups = mutableMapOf<Int, MutableList<UIMessage>>()
    for (item in originals) when (item) {
        is ModelResponse -> {
            val ids = steps.getValue(item.stepId).supplements
            if (ids.isNotEmpty()) ids.mapTo(groups.getOrPut(position) { mutableListOf() }) { inputs.getValue(it).asUserInput() }
            position += item.blocks.size
        }
        is HistoryInput -> if (item.origin == InputOrigin.Runtime) position += item.parts.size
        else -> Unit
    }
    return groups
}

private fun UIMessage.withStepInputs(groups: Map<Int, List<UIMessage>>): List<UIMessage> {
    if (parts.isEmpty()) return groups.values.flatten()
    if (groups.isEmpty()) return listOf(this)
    val message = this
    return buildList {
        var from = 0
        fun through(end: Int) {
            if (end > from) add(message.projectParts(parts.subList(from, end)) { from + it })
            from = end
        }
        for ((anchor, inputs) in groups) {
            val at = executionSegments.firstOrNull { it.originalStart >= anchor }?.start ?: parts.size
            through(at)
            addAll(inputs)
        }
        through(parts.size)
    }
}
