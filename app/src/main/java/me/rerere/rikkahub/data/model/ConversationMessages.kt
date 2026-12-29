package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.ai.branchKey
import me.rerere.rikkahub.data.ai.canStillCarryPending
import me.rerere.rikkahub.data.ai.context.blockVersion
import me.rerere.ai.core.ApprovalGate
import me.rerere.rikkahub.data.ai.changeCandidate
import me.rerere.rikkahub.data.ai.settle
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishPendingTools
import me.rerere.ai.ui.hasGoogleThoughtSignatures
import me.rerere.ai.ui.projectParts
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.service.debugExecutionTools
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * 删除一条消息：节点里没有别的分支时整个节点一起删掉，否则选中的分支向前收拢。
 * 消息不存在时返回 null。
 */
internal fun Conversation.deleteMessage(messageId: Uuid): Conversation? {
    val targetNodeIndex = messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
    if (targetNodeIndex == -1) return null

    if (messageNodes[targetNodeIndex].candidates != null) {
        if (messageNodes[targetNodeIndex].selectedId != messageId) return null
        val deletingWholeNode = checkNotNull(messageNodes[targetNodeIndex].candidates).size == 1
        val nodes = messageNodes.mapIndexedNotNull { index, node ->
            val candidates = checkNotNull(node.candidates)
            if (index == targetNodeIndex) {
                val kept = candidates.filterNot { it.id == messageId }
                if (kept.isEmpty()) null else node.copy(candidates = kept, selectIndex = minOf(node.selectIndex, kept.lastIndex))
            } else if (index > targetNodeIndex) {
                val prefixKey = if (deletingWholeNode) null else branchKey(index)
                var changed = false
                val updated = candidates.map { candidate ->
                    val losesQuestion = candidate.questionId == messageId
                    val altPrefixKey = if (!deletingWholeNode && targetNodeIndex < index - 1 &&
                        candidate.questionId != null && messageNodes[index - 1].selectedId != candidate.questionId
                    ) {
                        me.rerere.rikkahub.data.ai.context.fingerprint(buildString {
                            for (i in 0 until index) {
                                val current = messageNodes[i]
                                val selectedId = if (i == index - 1) candidate.questionId else current.selectedId
                                append(current.id).append(':').append(selectedId).append(';')
                            }
                        })
                    } else null
                    val losesPrefix = deletingWholeNode ||
                        (prefixKey != null && candidate.execution?.branchKey == prefixKey) ||
                        (altPrefixKey != null && candidate.execution?.branchKey == altPrefixKey)
                    val returnPending = (losesQuestion || losesPrefix) && candidate.pending.any { !it.returned }
                    if (!losesQuestion && !returnPending) candidate
                    else {
                        changed = true
                        candidate.copy(
                            questionRemoved = candidate.questionRemoved || losesQuestion,
                            pending = if (returnPending) candidate.pending.map { it.copy(returned = true) } else candidate.pending,
                        )
                    }
                }
                if (changed) node.copy(candidates = updated) else node
            } else node
        }
        return copy(messageNodes = nodes).withRegeneration(null).retireOrphanedPending()
    }
    val updatedNodes = messageNodes.mapIndexedNotNull { index, node ->
        if (index != targetNodeIndex) return@mapIndexedNotNull node
        val nextMessages = node.messages.filterNot { it.id == messageId }
        if (nextMessages.isEmpty()) return@mapIndexedNotNull null
        node.copy(messages = nextMessages, selectIndex = node.selectIndex.coerceAtMost(nextMessages.lastIndex))
    }
    return copy(messageNodes = updatedNodes)
}

/**
 * Mark unreturned pending supplements as returned only when their owning execution has
 * permanently lost a reachable receiver (never for temporarily hidden or waiting candidates).
 */
internal fun Conversation.retireOrphanedPending(): Conversation {
    var changed = false
    val nodes = messageNodes.mapIndexed { nodeIndex, node ->
        val candidates = node.candidates ?: return@mapIndexed node
        var nodeChanged = false
        val updated = candidates.map { candidate ->
            if (candidate.pending.none { !it.returned }) return@map candidate
            val canCarry = canStillCarryPending(nodeIndex, candidate)
            val runId = candidate.execution?.id
            val nextPending = candidate.pending.map { entry ->
                if (!entry.returned && (!canCarry || entry.executionId != runId)) entry.copy(returned = true) else entry
            }
            if (nextPending != candidate.pending) {
                nodeChanged = true
                candidate.copy(pending = nextPending)
            } else candidate
        }
        if (nodeChanged) {
            changed = true
            node.copy(candidates = updated)
        } else node
    }
    return if (changed) copy(messageNodes = nodes) else this
}

internal class ToolPartEditException : IllegalArgumentException("Tool call parts can only be preserved unchanged")

/**
 * 用 [parts] 替换消息的内容，作为原节点的新分支。消息不存在时原样返回。
 */
internal fun Conversation.editMessage(
    messageId: Uuid,
    parts: List<UIMessagePart>,
    delegatedBy: String? = null,
): Conversation {
    val node = getMessageNodeByMessageId(messageId) ?: return this
    val original = node.messages.first { it.id == messageId }
    val originalCalls = original.getTools().toMutableList()
    // The editor can keep existing parts, but cannot mint a local tool call or replace its authority.
    if (parts.filterIsInstance<UIMessagePart.Tool>().any { !originalCalls.remove(it) }) throw ToolPartEditException()
    val candidate = node.selectedCandidate
    if (candidate != null) {
        require(candidate.id == messageId) { "Candidate changed" }
        val input = candidate.originals.singleOrNull() as? HistoryInput
        val next = if (input != null) {
            // Do not upgrade a notice or delegated input into a personal instruction.
            HistoryCandidate.input(HistoryInput(delegatedBy?.let { InputOrigin.Delegated(it) } ?: input.origin, parts))
        } else {
            val revision = AuthoredText(node.role, parts.map { it.asQuotation() }, revised = messageId)
            HistoryCandidate(revision.id, candidate.questionId, listOf(revision), questionRemoved = candidate.questionRemoved)
        }
        val edited = addCandidate(node.id, next).withRegeneration(null).retireOrphanedPending()
        if (contextState.omitted.isEmpty()) return edited
        // A text edit must not re-upload retained media. Edits from both adapters retain the
        // server-side blocks; equal-looking duplicates are conservatively kept omitted.
        val omitted = contextState.omitted.associateBy { it.source }
        val kept = candidate.originalRows().flatMap { row ->
            row.parts.mapIndexedNotNull { index, part ->
                omitted[ContextSource(row.id, index, row.blockVersion(index))]?.let { part to it.bytes }
            }
        }
        val row = next.originalRows().single()
        val rebound = row.parts.mapIndexedNotNull { index, part ->
            val bytes = kept.firstOrNull { it.first == part }?.second ?: return@mapIndexedNotNull null
            OmittedBlock(ContextSource(row.id, index, row.blockVersion(index)), bytes)
        }
        return edited.copy(contextState = edited.contextState.copy(omitted = contextState.omitted + rebound))
    }
    // An edit is a new branch, not a new execution. Carry only original, identifiable
    // parts. Equal replacement text alone is not evidence that the model authored it.
    val used = mutableSetOf<Int>()
    val retained = original.projectParts(parts) { index ->
        val part = parts[index]
        // Web edits deserialize the retained blocks. An ambiguous duplicate stays unknown.
        val old = original.parts.indices.singleOrNull { original.parts[it] === part }
            ?: if (part !is UIMessagePart.Text) original.parts.indices.singleOrNull { original.parts[it] == part } else null
        old?.takeIf(used::add)
    }
    val edited = UIMessage(
        role = node.role,
        parts = parts.map { part ->
            if (part is UIMessagePart.Tool && part.needsLocalHandling) {
                // An edit can quote an operation, not transfer its approval or execution binding.
                part.copy(retired = true, interactionId = null, executionScope = null, delegation = null)
            } else part
        },
        legacyModelId = original.legacyModelId,
        legacyModelSnapshot = original.legacyModelSnapshot,
        partialToolSteps = retained.partialToolSteps,
        executionSegments = retained.executionSegments.map { it.copy(originalStart = it.start, intact = false) },
    )
    return upsertMessage(node.id, edited)
}

/** 设置消息的翻译，[translation] 为 null 时清除；消息不存在时原样返回 */
internal fun Conversation.withTranslation(messageId: Uuid, translation: String?): Conversation {
    val node = getMessageNodeByMessageId(messageId) ?: return this
    if (node.candidates != null) {
        if (node.selectedId != messageId) return this
        return changeCandidate(node.id) { it.copy(translation = translation) }
    }
    return upsertMessage(node.id, node.messages.first { it.id == messageId }.copy(translation = translation))
}

/** 切换节点选中的分支，调用方负责校验节点和下标 */
internal fun Conversation.selectBranch(nodeId: Uuid, selectIndex: Int): Conversation {
    val index = messageNodes.indexOfFirst { it.id == nodeId }
    if (index < 0 || messageNodes[index].selectIndex == selectIndex) return this
    val selected = copy(messageNodes = messageNodes.toMutableList().apply {
        this[index] = this[index].copy(selectIndex = selectIndex)
    }).withRegeneration(null).retireOrphanedPending()
    // A previously hidden reply might have lost its job after a decision was saved.
    // Never apply this recovery to an ordinary upsert or a newly published checkpoint.
    return if (index == messageNodes.lastIndex && config?.acp == null) selected.recoverInterruptedTurn() else selected
}

internal fun Conversation.withNodeFavorite(nodeId: Uuid, favorite: Boolean): Conversation = copy(
    messageNodes = messageNodes.map { node ->
        if (node.id == nodeId) node.copy(isFavorite = favorite) else node
    }
)

/** Resolve the active branch's unanswered call. Never guess if two live calls reuse an id. */
internal fun Conversation.approvalTarget(
    toolCallId: String,
    decision: ToolApprovalState,
    source: ApprovalGate.Source = ApprovalGate.Source.GENERIC,
): Pair<Uuid, UIMessagePart.Tool>? {
    val node = replyNode ?: return null
    val message = node.currentMessage
    val tool = pendingToolCalls.singleOrNull { it.approvalId == toolCallId } ?: return null
    if (node.candidates == null && (node.messages.count { it.id == message.id } != 1 ||
        message.getTools().count { it.approvalId == toolCallId && !it.retired && !it.isExecuted } != 1)) return null
    val target = message.id to tool
    val interaction = when (tool.toolName) {
        in debugExecutionTools -> ApprovalGate.Interaction.LOCAL_PROPOSAL
        ASK_USER_TOOL_NAME -> ApprovalGate.Interaction.ANSWER
        else -> ApprovalGate.Interaction.CONFIRM
    }
    return target.takeIf { ApprovalGate.acceptsDecision(tool, interaction, source, decision) }
}

/** Recheck on the latest in-memory conversation before persisting a decision. */
internal fun Conversation.withToolApproval(
    toolCallId: String,
    approvalState: ToolApprovalState,
    source: ApprovalGate.Source = ApprovalGate.Source.GENERIC,
): Conversation? {
    val (messageId, tool) = approvalTarget(toolCallId, approvalState, source) ?: return null
    val node = replyNode?.takeIf { it.currentMessage.id == messageId } ?: return null
    if (node.candidates != null) return changeCandidate(node.id) { candidate ->
        candidate.append(CallDecision(Uuid.parse(tool.approvalId), approvalState))
    }
    val message = node.currentMessage
    return upsertMessage(node.id, message.copy(parts = message.parts.map { part ->
        if (part === tool) tool.copy(approvalState = approvalState, outcomeUnknown = false) else part
    }))
}

/**
 * 生成被停止时，最后一条消息里还没执行的工具补上取消的结果，否则这条消息之后没法继续发给模型。
 * 没有需要补的工具时返回 null。
 */
internal fun UIMessage.withInterruptedTools() = finishPendingTools(::cancelToolByUser)

internal fun Conversation.cancelInterruptedTools(): Conversation? {
    val lastNode = messageNodes.lastOrNull() ?: return null
    if (lastNode.candidates != null) return null
    val updatedMessage = lastNode.currentMessage.withInterruptedTools()
    if (updatedMessage === lastNode.currentMessage) return null
    return upsertMessage(lastNode.id, updatedMessage)
}

private fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool = tool.copy(
    output = listOf(
        UIMessagePart.Text(
            """{"status":"cancelled","error":"Generation interrupted before a final tool result was saved."}"""
        )
    ),
    isInterrupted = true,
    // 执行到一半被停止的工具，耗时算到取消为止
    finishedAt = tool.finishedAt ?: tool.startedAt?.let { Clock.System.now() },
)

/** Only a new-format, in-flight checkpoint is evidence of an interrupted run. Normal pending
 * approvals survive a restart. Loading history never starts a job. */
internal fun Conversation.recoverInterruptedTurn(): Conversation {
    val node = replyNode
    val candidate = node?.selectedCandidate
    if (candidate != null) {
        val run = candidate.execution ?: return retireOrphanedPending()
        if (run.conversationId != id) return retireOrphanedPending()
        val reason = candidate.settlement?.reason
        val settled = when {
            reason == null -> changeCandidate(node.id) {
                it.settle(if (it.calls.values.any { call -> call.isPending }) AssistantStopReason.AWAITING_APPROVAL
                    else AssistantStopReason.ERROR)
            }
            reason == AssistantStopReason.AWAITING_APPROVAL && candidate.calls.values.none { it.isPending } -> {
                // All decisions committed, but no successor took ownership. Do not auto-run on reopen.
                if (candidate.pending.all { it.returned }) this
                else changeCandidate(node.id) { it.copy(pending = it.pending.map { entry -> entry.copy(returned = true) }) }
            }
            else -> this
        }
        return settled.retireOrphanedPending()
    }
    if (messageNodes.any { it.candidates != null }) return retireOrphanedPending()
    val message = replyNode?.currentMessage ?: return this
    val orphan = message.stopReason == AssistantStopReason.RUNNING ||
        (message.stopReason == AssistantStopReason.AWAITING_APPROVAL && message.getTools().none { it.isPending })
    if (!orphan) return this
    return updateMessageById(message.id) { current ->
        current.finishPendingTools(::cancelToolByUser).copy(stopReason = AssistantStopReason.ERROR)
    }
}

/** Recovery is a replay preference, not deletion of persisted signatures or content. */
internal fun Conversation.withGoogleThoughtSignaturesIgnored(messageId: Uuid, ignored: Boolean): Conversation {
    val answer = messageNodes.firstOrNull { it.selectedId == messageId }?.selectedCandidate
    if (answer != null) {
        if (!answer.isAnswer || ignored && answer.originalRows().none { it.hasGoogleThoughtSignatures() }) return this
        val previous = contextState.ignoreSignatures
        return copy(contextState = contextState.copy(ignoreSignatures =
            if (ignored) previous + answer.id else previous - answer.id))
    }
    return updateMessageById(messageId) { message ->
        if (message.role != MessageRole.ASSISTANT ||
            (ignored && !message.hasGoogleThoughtSignatures())
        ) {
            message
        } else {
            message.copy(ignoreGoogleThoughtSignatures = ignored)
        }
    }
}

/** Supplement labels and their user inputs are not assistant-authored editable blocks. */
internal fun HistoryCandidate.supplementIndices(): List<Int> = if (originals.none { it is ModelStep && it.supplements.isNotEmpty() }) {
    emptyList()
} else originalRows().transcriptRows().filter { it.original.originalSite?.supplement == true }
    .flatMap { (it.start - 1) until it.end }
