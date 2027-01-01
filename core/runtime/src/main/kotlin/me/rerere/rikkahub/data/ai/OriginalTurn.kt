package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.material
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.agent.OriginalCheckpoint
import me.rerere.ai.agent.StepInput
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkahub.data.ai.context.fingerprint
import me.rerere.rikkahub.data.ai.context.version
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
fun Conversation.branchKey(position: Int, openingId: Uuid? = null): String = fingerprint(buildString {
    for (i in 0 until position) {
        val node = messageNodes[i]
        val selected = if (i == position - 1 && openingId != null) openingId else node.selectedId
        append(node.id).append(':').append(selected).append(';')
    }
})

/** Action tokens are ephemeral. Do not change branchKey: it is already stored in ExecutionStart. */
class HistoryActionScopes(private val chat: Conversation) {
    private val nodes = chat.messageNodes
    private val prefixes = ArrayList<String>()

    // One pass for an entire Web snapshot, no per-row serialization of the conversation.
    fun prefix(index: Int): String {
        while (prefixes.size <= index) {
            val node = nodes[prefixes.size]
            prefixes += fingerprint("${prefixes.lastOrNull().orEmpty()}:${node.id}:${node.selectedId}")
        }
        return prefixes[index]
    }

    // A user retry truncates nodes; a delete can also orphan downstream inputs. Include hidden candidates,
    // durable progress and pending revisions. Never use a preview or rebuild v2 display bodies.
    val truncation by lazy {
        fingerprint(buildString {
            append(chat.id).append(';')
            for (node in nodes) {
                append(node.id).append(':').append(node.selectedId)
                val candidates = node.candidates
                if (candidates == null) {
                    for (message in node.messages) {
                        // In v1 approval/results can change a part without adding another part.
                        append('/').append(message.id).append(':').append(message.version())
                            .append(':').append(message.stopReason).append(':').append(message.finishedAt)
                    }
                } else for (candidate in candidates) {
                    append('/').append(candidate.id).append(':').append(candidate.originals.lastOrNull()?.id)
                    for (pending in candidate.pending) {
                        append('+').append(pending.input.id).append(':').append(pending.revision).append(':').append(pending.returned)
                    }
                }
                append(';')
            }
        })
    }

    fun regenerate(index: Int): String? {
        if (chat.config?.acp != null) return null
        val node = nodes.getOrNull(index) ?: return null
        return when (node.role) {
            MessageRole.USER -> truncation
            MessageRole.ASSISTANT -> {
                if (!chat.hasOpeningInput(index)) return null
                val tail = node.selectedCandidate?.originals?.lastOrNull()?.id
                fingerprint("${prefix(index)}:$tail")
            }
            else -> null
        }
    }
}

/** A deleted original question cannot be replaced with a neighbouring input. */
private fun Conversation.hasOpeningInput(index: Int): Boolean {
    val opening = messageNodes.getOrNull(index - 1) ?: return false
    if (opening.role != MessageRole.USER) return false
    val answer = messageNodes.getOrNull(index)?.selectedCandidate ?: return opening.candidates == null
    if (!answer.isAnswer || answer.questionRemoved || opening.candidates == null) return false
    // Regenerating an unbound transcript starts a fresh answer to the selected input.
    // Never infer a link for continuation or substitute a neighbour for a bound question.
    val question = answer.questionId ?: return true
    return opening.candidates?.any { it.id == question } == true
}

fun Conversation.prefixKey(messageId: Uuid): String? {
    val index = messageNodes.indexOfFirst { it.selectedId == messageId }
    return if (index < 0) null else HistoryActionScopes(this).prefix(index)
}

fun Conversation.regenerateScope(messageId: Uuid): String? =
    HistoryActionScopes(this).regenerate(messageNodes.indexOfFirst { it.selectedId == messageId })

/** Locating the original inbox grants no authority to send on the current branch. */
fun Conversation.pendingOwner(target: SupplementTarget): HistoryCandidate? {
    val node = messageNodes.getOrNull(target.run.position) ?: return null
    if (target.run.conversationId != id || node.id != target.nodeId) return null
    return node.selectedCandidate?.takeIf { it.id == target.replyId && it.execution == target.run }
}

fun Conversation.owns(target: SupplementTarget): Boolean {
    val index = target.run.position
    if (index <= 0 || config?.acp != null || target.replyId in contextState.excludedMessages) return false
    val current = pendingOwner(target) ?: return false
    return !current.questionRemoved && current.questionId !in contextState.excludedMessages &&
        current.questionId == messageNodes[index - 1].selectedId && branchKey(index) == target.run.branchKey
}

/**
 * True when [candidate]'s latest execution can still legitimately receive or carry unreturned
 * pending supplements (either right now or after reverting a temporary candidate switch,
 * exclusion, or model choice). False when its receiver is permanently lost (deleted opening
 * question, shifted position, retired non-tail regeneration, ACP, or terminal settlement).
 */
fun Conversation.canStillCarryPending(nodeIndex: Int, candidate: HistoryCandidate): Boolean {
    if (config?.acp != null || !candidate.isAnswer || candidate.questionRemoved) return false
    val run = candidate.execution ?: return false
    if (run.conversationId != id || run.position != nodeIndex || nodeIndex <= 0) return false
    val opening = messageNodes.getOrNull(nodeIndex - 1) ?: return false
    val qid = candidate.questionId ?: return false
    if (opening.candidates?.any { it.id == qid } != true) return false
    val isReplySlot = nodeIndex == messageNodes.lastIndex || contextState.regeneratingReplyId == candidate.id
    if (!isReplySlot) return false
    return when (candidate.settlement?.reason) {
        null -> true
        AssistantStopReason.AWAITING_APPROVAL -> candidate.calls.values.any { it.isPending }
        AssistantStopReason.RUNNING -> candidate.canResumeOriginal()
        else -> false
    }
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
    diagnostic: Boolean = false,
): Pair<Conversation, SupplementTarget> {
    check(config?.acp == null)
    val position = messageNodes.indexOfFirst { it.id == nodeId }.let { if (it < 0) messageNodes.size else it }
    check(position > 0) { "Missing opening input" }
    val opening = messageNodes[position - 1]
    val inherited = continuedId != null && messageNodes[position].selectedCandidate?.execution?.diagnostic == true
    val run = ExecutionStart(id, destination, position, branchKey(position), diagnostic = diagnostic || inherited)
    val input = opening.selectedId
    val candidate = if (continuedId == null) {
        check(opening.selectedCandidate?.role == MessageRole.USER) { "Opening node is not a user input" }
        if (position < messageNodes.size) check(hasOpeningInput(position)) { "Original question no longer precedes reply" }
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
    val history = nodes.contextMaterials()
    val extra = selected.map { it.input.material(reply) }
    val scope = contextState
    return StepInput(history, selected) { projected ->
        scope.modelHistory(projected).filterNot { it.parts.isEmpty() } + extra
    }
}
