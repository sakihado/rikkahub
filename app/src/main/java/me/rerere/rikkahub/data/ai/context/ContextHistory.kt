package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.CompletedBatch
import me.rerere.ai.ui.withoutUncommittedPreview
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.rikkahub.data.model.ContextCheckpoint
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.CoveredMessage
import me.rerere.rikkahub.data.model.TrimmedOutput
import me.rerere.rikkahub.data.model.markTrimmedOutputs
import kotlin.uuid.Uuid

/** A snapshot scoped to the exact selected prefix, including the running agent's committed parts. */
internal class ContextHistory(
    val original: List<UIMessage>,
    val state: ConversationContext,
) {
    constructor(conversation: Conversation) : this(conversation.currentMessages, conversation.contextState)

    private val branch = original.map { it.withoutUncommittedPreview() }
    // A checkpoint on a different response at ANY node in the prefix cannot be reused.
    val checkpoints: List<ContextCheckpoint> = buildList {
        var start = 0
        for (entry in state.checkpoints) {
            if (entry.parentId != lastOrNull()?.id || (entry.covered.isEmpty() && entry.batch == null)) continue
            if (start + entry.covered.size > branch.size) continue
            if (!entry.covered.indices.all { branch[start + it].coverage() == entry.covered[it] }) continue
            val batch = entry.batch
            if (batch != null) {
                val user = branch.getOrNull(start + entry.covered.size)
                val reply = branch.getOrNull(start + entry.covered.size + 1)
                if (user?.id != batch.userId || reply?.id != batch.replyId || reply.parts.size <= batch.throughParts) continue
                val last = reply.parts.take(batch.throughParts).filterIsInstance<UIMessagePart.Tool>().lastOrNull()
                if (last?.toolCallId != batch.lastCallId || !last.isExecuted) continue
            }
            add(entry)
            start += entry.covered.size
        }
    }
    val checkpoint get() = checkpoints.lastOrNull()
    val start = checkpoints.sumOf { it.covered.size }
    private val byMessage = state.trimmed.groupBy { it.messageId }
    fun display(message: UIMessage) = message.markTrimmedOutputs(byMessage[message.id].orEmpty())
    private fun offset(id: Uuid) = checkpoint?.batch?.takeIf { it.replyId == id }?.throughParts ?: 0
    val active by lazy {
        branch.drop(start).map { original ->
            val message = display(original)
            val skip = offset(message.id)
            if (skip == 0) message else message.copy(
                parts = message.parts.drop(skip),
                committedPartCount = message.committedPartCount?.minus(skip),
            )
        }
    }

    /** A reply can gain tool results without changing its ID; reject stale handoff writes. */
    fun matches(conversation: Conversation): Boolean {
        val latest = conversation.contextState
        if (latest.checkpoints != state.checkpoints || latest.trimmed != state.trimmed) return false
        return original.indices.all { index ->
            val current = conversation.messageNodes.getOrNull(index)?.currentMessage
            val previous = original[index]
            current?.id == previous.id && current.parts == previous.parts
        }
    }

    fun trimmed(targets: List<TrimmableStepSize>): ContextHistory {
        val refs = targets.map { TrimmedOutput(it.messageId, it.toolCallId, it.partIndex + offset(it.messageId), it.bytes) }
        return ContextHistory(original, state.copy(trimmed = state.trimmed + refs))
    }

    fun compacted(count: Int, summary: String, batch: CompletedBatch? = null): ContextHistory {
        require(count in 0..active.size && (count > 0 || batch != null) && summary.isNotBlank())
        val next = ContextCheckpoint(
            parentId = checkpoint?.id,
            covered = branch.drop(start).take(count).map { it.coverage() },
            batch = batch,
            handoff = summary,
        )
        return ContextHistory(original, state.copy(checkpoints = state.checkpoints + next))
    }

    companion object {
        /** Regenerating an earlier reply must not expose future messages or the abandoned alternative. */
        fun recall(conversation: Conversation, regenerateNodeId: Uuid?, replyId: Uuid?): List<UIMessage> {
            if (regenerateNodeId == null) return conversation.currentMessages
            val index = conversation.messageNodes.indexOfFirst { it.id == regenerateNodeId }
            if (index < 0) return emptyList()
            val reply = conversation.messageNodes[index].currentMessage
            return conversation.currentMessages.take(index + if (reply.id == replyId) 1 else 0)
        }
    }
}

private fun UIMessage.coverage() = CoveredMessage(id, parts.size)
