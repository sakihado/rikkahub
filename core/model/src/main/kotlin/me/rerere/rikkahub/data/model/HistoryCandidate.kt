package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import me.rerere.ai.ui.ToolApprovalState
import kotlin.uuid.Uuid

/** A join of original facts, never a durable grant. A pending sibling remains pending after an answer. */
data class HistoryCall(
    val responseId: Uuid,
    val declaration: ResponseBlock.Call,
    val decision: CallDecision? = null,
    val result: LocalResult? = null,
    val dispatch: CallDispatch? = null,
    val retired: Boolean = false,
) {
    val unknown get() = dispatch != null && result == null
    val open get() = !retired && result == null && dispatch == null
    val isPending get() = open && declaration.requiresDecision && decision == null
    val approval get() = decision?.decision ?: if (isPending) ToolApprovalState.Pending else ToolApprovalState.Auto
}

/** A candidate answers one specific opening input across executions. It has no writable combined body. */
@Serializable
data class HistoryCandidate(
    val id: Uuid,
    val questionId: Uuid?,
    val originals: List<HistoryOriginal>,
    val pending: List<PendingSupplement> = emptyList(),
) {
    val isAnswer get() = questionId != null

    @Transient
    val calls: Map<Uuid, HistoryCall> = if (questionId == null) {
        require(pending.isEmpty())
        require(originals.single() is HistoryInput && originals.single().id == id)
        emptyMap()
    } else {
        require(questionId != id)
        indexCalls()
    }

    fun append(vararg items: HistoryOriginal) = copy(originals = originals + items)

    /** Validate relations on creation and restore; never repair a missing link by proximity or name. */
    private fun indexCalls(): Map<Uuid, HistoryCall> {
        val ids = hashSetOf(id)
        val steps = mutableMapOf<Uuid, ModelStep>()
        val attempts = mutableMapOf<Uuid, Uuid>()
        var run: ExecutionStart? = null
        val runs = mutableSetOf<Uuid>()
        val responses = mutableSetOf<Uuid>()
        val supplements = mutableListOf<Uuid>()
        val byId = linkedMapOf<Uuid, HistoryCall>()
        for (item in originals) {
            require(ids.add(item.id)) { "Duplicate original" }
            when (item) {
                is ExecutionStart -> {
                    require(run == null && runs.add(item.id))
                    require(item.position > 0 && item.branchKey.isNotBlank())
                    run = item
                }
                is ExecutionEnd -> {
                    require(item.executionId == run?.id)
                    require(item.interruptedText == null || responses.isEmpty())
                    run = null
                }
                is ModelAttempt -> {
                    require(steps.getValue(item.stepId).executionId == run?.id && item.stepId !in responses)
                    require(item.stepId !in attempts.values)
                    attempts[item.id] = item.stepId
                }
                is AttemptFailure -> require(attempts.remove(item.attemptId) != null)
                is CallDispatch -> {
                    val call = byId.getValue(item.callId)
                    require(run?.id == item.executionId && call.open && !call.isPending)
                    require(call.approval == ToolApprovalState.Auto || call.approval == ToolApprovalState.Approved)
                    byId[item.callId] = call.copy(dispatch = item)
                }
                is RetiredCall -> {
                    val call = byId.getValue(item.callId)
                    require(!call.retired && call.result == null)
                    byId[item.callId] = call.copy(retired = true)
                }
                is HistoryInput -> when (item.origin) {
                    InputOrigin.User -> supplements.add(item.id)
                    InputOrigin.Runtime -> Unit
                    is InputOrigin.Delegated -> error("Delegated input is not a user supplement")
                }
                is ModelStep -> {
                    if (runs.isNotEmpty()) require(run != null && item.executionId == run.id && item.source.sameTarget(run.source))
                    steps[item.id] = item
                    require(item.supplements == supplements) { "Missing, reordered or reused supplement" }
                    supplements.clear()
                }
                is ModelResponse -> {
                    require(item.stepId in steps && responses.add(item.stepId)) { "Missing or already answered step" }
                    if (runs.isNotEmpty()) require(item.attemptId != null && steps.getValue(item.stepId).executionId == run?.id)
                    if (item.attemptId != null) require(attempts.remove(item.attemptId) == item.stepId)
                    for (block in item.blocks) if (block is ResponseBlock.Call) {
                        require(ids.add(block.id)) { "Duplicate local call" }
                        byId[block.id] = HistoryCall(item.id, block)
                    }
                }
                is CallDecision -> {
                    val call = byId.getValue(item.callId)
                    require(call.isPending && call.result == null)
                    require(item.decision !is ToolApprovalState.Answered || call.declaration.name == "ask_user")
                    byId[item.callId] = call.copy(decision = item)
                }
                is LocalResult -> {
                    val call = byId.getValue(item.callId)
                    require(!call.retired && call.result == null)
                    if (item.outcome != LocalResult.Outcome.DENIED) require(!call.isPending && call.approval !is ToolApprovalState.Denied)
                    if (call.dispatch != null) require(call.dispatch.executionId == run?.id)
                    byId[item.callId] = call.copy(result = item)
                }
            }
        }
        require(supplements.isEmpty()) { "Unassigned supplements are not history" }
        require(pending.all { it.executionId in runs }) { "Unknown supplement owner" }
        require(pending.all { ids.add(it.input.id) }) { "Supplement already committed" }
        return byId
    }

    companion object {
        fun input(input: HistoryInput) = HistoryCandidate(input.id, null, listOf(input))
        fun answer(questionId: Uuid, id: Uuid = Uuid.random()) = HistoryCandidate(id, questionId, emptyList())
    }
}

/** Append at a known site. Adding a candidate selects it; appending to it never moves the selection. */
fun Conversation.addCandidate(nodeId: Uuid, candidate: HistoryCandidate): Conversation {
    val index = messageNodes.indexOfFirst { it.id == nodeId }
    val nodes = messageNodes.toMutableList()
    if (index < 0) {
        nodes += MessageNode(id = nodeId, candidates = listOf(candidate))
    } else {
        val node = nodes[index]
        val candidates = requireNotNull(node.candidates) + candidate
        nodes[index] = node.copy(candidates = candidates, selectIndex = candidates.lastIndex)
    }
    return copy(messageNodes = nodes)
}

fun Conversation.appendOriginals(nodeId: Uuid, candidateId: Uuid, vararg items: HistoryOriginal): Conversation {
    val nodes = messageNodes.toMutableList()
    val index = nodes.indexOfFirst { it.id == nodeId }
    require(index >= 0)
    val node = nodes[index]
    val candidates = requireNotNull(node.candidates).toMutableList()
    val position = candidates.indexOfFirst { it.id == candidateId }
    require(position >= 0)
    candidates[position] = candidates[position].append(*items)
    nodes[index] = node.copy(candidates = candidates)
    return copy(messageNodes = nodes)
}

fun List<MessageNode>.validateHistory() {
    val inputs = mutableSetOf<Uuid>()
    val ids = mutableSetOf<Uuid>()
    for (node in this) {
        for (candidate in requireNotNull(node.candidates)) {
            require(ids.add(candidate.id)) { "Duplicate candidate" }
            if (candidate.isAnswer) {
                require(candidate.questionId in inputs) { "Missing opening input" }
            } else {
                inputs.add(candidate.id)
            }
        }
    }
}
