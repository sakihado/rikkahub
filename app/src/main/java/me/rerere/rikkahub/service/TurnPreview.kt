package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.SupplementTarget
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.committedAnnotations
import me.rerere.ai.ui.finishReasoning
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.withInterruptedTools
import kotlin.uuid.Uuid

/** A single disposable overlay. baseVersion is session-local, not a DB checkpoint or SSE sequence. */
data class TurnPreview(
    val conversationId: Uuid,
    val incarnation: Int,
    val turnId: String,
    val nodeId: Uuid,
    val baseVersion: Long,
    val message: UIMessage,
) {
    val messageId get() = message.id
}

/** Identity, not the job slot: an approval can already be queued behind the running collector. */
internal class ReplyTurn(
    val conversationId: Uuid, val incarnation: Int, val turnId: String, val nodeId: Uuid,
    val slot: Uuid? = null,
) {
    // Guarded by the owning session. A terminal event can precede automatic approval and final flush.
    var settled = false
    var target: SupplementTarget? = null
}

/** Only presentation consumers get this pair. Never store a second tree in the session. */
data class ConversationDisplay(val committed: Conversation, val preview: TurnPreview?) {
    val nodes: List<MessageNode>
        get() {
            val overlay = preview ?: return committed.messageNodes
            val index = committed.messageNodes.indexOfFirst { it.id == overlay.nodeId }
            val node = committed.messageNodes.getOrNull(index)
            if (node?.candidates == null) return committed.upsertMessage(overlay.nodeId, overlay.message).messageNodes
            // A presentation-only node, never written back to the session.
            val projected = node.messages.toMutableList().also { it[node.selectIndex] = overlay.message }
            return committed.messageNodes.toMutableList().also {
                it[index] = MessageNode(node.id, projected, node.selectIndex, node.isFavorite)
            }
        }
}

/** Compare coordinates only. Approval and checkpoint validation also compare the actual input. */
internal fun Conversation.sameSelection(other: Conversation): Boolean = messageNodes === other.messageNodes ||
    messageNodes.size == other.messageNodes.size && messageNodes.indices.all { i ->
        val a = messageNodes[i]
        val b = other.messageNodes[i]
        a === b || a.id == b.id && a.selectedId == b.selectedId
    }

/** Display metadata is not agent input. Don't overwrite an edit to the actual continued reply. */
internal fun Conversation.sameReplyBase(other: Conversation, replyId: Uuid?): Boolean {
    if (messageNodes === other.messageNodes) return true
    if (messageNodes.size != other.messageNodes.size) return false
    return messageNodes.indices.all { index ->
        val a = messageNodes[index]
        val b = other.messageNodes[index]
        if (a === b) return@all true
        if (a.id != b.id || a.selectIndex != b.selectIndex) return@all false
        if (a.candidates != null) {
            val old = a.selectedCandidate
            val new = b.selectedCandidate
            return@all old?.id == new?.id && old?.originals == new?.originals
        }
        val old = a.currentMessage
        val new = b.currentMessage
        old === new || old.copy(
            translation = if (old.id == replyId) old.translation else new.translation,
        ) == new
    }
}

/** Only the confirmed prefix can contain executable calls, even if streamed JSON already parses. */
internal fun UIMessage.interruptedReply(base: UIMessage?, reason: AssistantStopReason): UIMessage {
    val prefix = base?.parts.orEmpty()
    // An old reply without a checkpoint has no boundary at which a future request can
    // strip a preview. Do not invent a resumable checkpoint for it.
    val tail = if (base != null && base.committedPartCount == null) emptyList()
        else parts.drop(prefix.size).filterNot { it is UIMessagePart.Tool }
    // The display overlay may even be the next step's validated MessageUpdated, delivered
    // just before a cancelled checkpoint. Only the committed base owns stats and sources.
    val safe = (base ?: UIMessage(id = id, role = role, parts = emptyList(), createdAt = createdAt)).copy(
        parts = prefix + tail,
        annotations = base?.committedAnnotations().orEmpty(),
        finishedAt = finishedAt,
        committedPartCount = if (base == null) 0 else base.committedPartCount,
        stopReason = reason,
    )
    return (if (reason == AssistantStopReason.CANCELLED) safe.withInterruptedTools() else safe).finishReasoning()
}

/** A v2 stream contains one unconfirmed response only. Preserve the prior committed rows
 * for both local and SSE observation; never feed this overlay into context or storage. */
internal fun UIMessage.withPreviewTail(tail: UIMessage): UIMessage {
    require(id == tail.id)
    return copy(parts = parts + tail.parts, annotations = annotations + tail.annotations,
        outputStart = parts.size, committedPartCount = parts.size, lastUsage = null,
        previewSource = tail.previewSource, emptyRequestSource = null, stopReason = AssistantStopReason.RUNNING)
}
