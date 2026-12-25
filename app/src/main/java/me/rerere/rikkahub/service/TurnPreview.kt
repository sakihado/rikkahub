package me.rerere.rikkahub.service

import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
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
internal class ReplyTurn(val conversationId: Uuid, val incarnation: Int, val turnId: String, val nodeId: Uuid) {
    // Guarded by the owning session. A terminal event can precede automatic approval and final flush.
    var settled = false
}

/** Only presentation consumers get this pair. Never store a second tree in the session. */
data class ConversationDisplay(val committed: Conversation, val preview: TurnPreview?) {
    val nodes: List<MessageNode>
        get() = preview?.let { committed.upsertMessage(it.nodeId, it.message).messageNodes } ?: committed.messageNodes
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
        val old = a.currentMessage
        val new = b.currentMessage
        old === new || old.copy(
            modelSnapshot = old.modelSnapshot ?: new.modelSnapshot,
            translation = if (old.id == replyId) old.translation else new.translation,
        ) == new
    }
}

/** Only the confirmed prefix can contain executable calls, even if streamed JSON already parses. */
internal fun UIMessage.interruptedReply(base: UIMessage?, reason: AssistantStopReason): UIMessage {
    val prefix = base?.parts.orEmpty()
    val tail = parts.drop(prefix.size).filterNot { it is UIMessagePart.Tool }
    val safe = copy(
        parts = prefix + tail,
        committedPartCount = if (base == null) 0 else base.committedPartCount,
        // Discarded attempts are recorded by UsageRecorder, never charged to the resumed branch.
        usage = base?.usage,
        lastUsage = null,
        estimatedInput = null,
        windowKey = null,
        generationTimeMs = base?.generationTimeMs,
        stepCount = base?.stepCount,
        modelSnapshot = modelSnapshot ?: base?.modelSnapshot,
        stopReason = reason,
    )
    return (if (reason == AssistantStopReason.CANCELLED) safe.withInterruptedTools() else safe).finishReasoning()
}
