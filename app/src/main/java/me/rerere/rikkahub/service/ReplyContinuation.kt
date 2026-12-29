package me.rerere.rikkahub.service

import kotlinx.coroutines.Job
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canContinueFromBreakpoint
import me.rerere.ai.ui.requiresHandover
import me.rerere.ai.ui.ExecutionSource
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.replyNode
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.model.execution
import me.rerere.rikkahub.data.ai.canResumeOriginal
import me.rerere.rikkahub.data.ai.owns
import me.rerere.rikkahub.data.ai.SupplementTarget
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import kotlin.uuid.Uuid

/** A command hint on the committed reply, never permission to dispatch. TurnEngine still
 * binds the actual executors, rechecks the prefix and closes calls before planning. */
internal enum class ReplyContinuation {
    NONE, APPROVAL, CONTINUE, HANDOVER, EXCLUDED, SELECT_MODEL;

    val canContinue get() = this == CONTINUE || this == HANDOVER
    val blocksDecision get() = this == HANDOVER || this == EXCLUDED || this == SELECT_MODEL
}

internal fun Conversation.continuation(destination: ExecutionSource?): ReplyContinuation {
    if (config?.acp != null) return ReplyContinuation.NONE
    val node = replyNode ?: return ReplyContinuation.NONE
    node.selectedCandidate?.let { candidate ->
        val run = candidate.execution ?: return ReplyContinuation.NONE
        if (!candidate.canResumeOriginal()) return ReplyContinuation.NONE
        if (candidate.id in contextState.excludedMessages || candidate.questionId in contextState.excludedMessages) {
            return ReplyContinuation.EXCLUDED
        }
        if (!owns(SupplementTarget(node.id, candidate.id, run))) return ReplyContinuation.NONE
        if (destination == null) return ReplyContinuation.SELECT_MODEL
        if (!isAwaitingToolApproval) return ReplyContinuation.CONTINUE
        return if (run.source.sameTarget(destination)) ReplyContinuation.APPROVAL else ReplyContinuation.HANDOVER
    }
    val tail = node.currentMessage
    if (!tail.canContinueFromBreakpoint(includePending = true)) {
        return if (isAwaitingToolApproval) ReplyContinuation.APPROVAL else ReplyContinuation.NONE
    }
    if (tail.id in contextState.excludedMessages) return ReplyContinuation.EXCLUDED
    if (destination == null) return ReplyContinuation.SELECT_MODEL
    if (tail.stopReason != AssistantStopReason.AWAITING_APPROVAL &&
        tail.parts.none { it is UIMessagePart.Tool && it.isPending }) return ReplyContinuation.CONTINUE
    return if (tail.requiresHandover(destination)) ReplyContinuation.HANDOVER else ReplyContinuation.APPROVAL
}

internal fun Conversation.continuableId(destination: ExecutionSource?, running: Boolean): Uuid? =
    if (running || !continuation(destination).canContinue) null else replyNode?.currentMessage?.id

/** Claim the same slot as normal generation without replacing another job. Re-read the
 * committed branch under the session lock, not the message that was mounted at tap time. */
internal fun ConversationSession.startBreakpointJob(
    messageId: Uuid,
    selected: (Conversation) -> ExecutionSource?,
    createLazyJob: (UIMessage) -> Job,
): Boolean = synchronized(this) {
    if (!isInitialized || getJob() != null) return false
    val chat = committed.value
    if (chat.continuableId(selected(chat), running = false) != messageId) return false
    setJob(createLazyJob(checkNotNull(chat.replyNode).currentMessage), cancelPrevious = false)
    true
}

/** Short-lived claim held by a command across suspension. A decision is never a request to
 * resume whichever message happens to be last after a write. No independent mutable state. */
internal class ReplyClaim internal constructor(
    val snapshot: Conversation,
    val version: Long,
) {
    val node = checkNotNull(snapshot.replyNode)
    val message get() = node.currentMessage

    fun current(session: ConversationSession): Boolean = synchronized(session) {
        val latest = session.committed.value
        session.baseVersion == version && latest.config?.acp == null &&
            latest.replyNode?.id == node.id && message.id !in latest.contextState.excludedMessages &&
            snapshot.sameReplyBase(latest, message.id)
    }
}

internal fun ConversationSession.claimReply(): ReplyClaim = synchronized(this) {
    ReplyClaim(committed.value, baseVersion)
}
