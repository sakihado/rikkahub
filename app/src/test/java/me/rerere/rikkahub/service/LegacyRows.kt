package me.rerere.rikkahub.service

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.prepareForResume
import me.rerere.rikkahub.data.model.*
import kotlin.uuid.Uuid

/** Wire-only comparisons for the frozen C01 baseline and legacy aggregate payloads. No
 * approval, scheduling, retry or settlement policy here: the production backend must succeed. */
internal suspend fun TurnEngine.compareWire(
    session: ConversationSession, turnId: String, breakpoint: UIMessage? = null,
    originals: Boolean, prepare: suspend (Conversation) -> PreparedTurn,
): TurnOutcome {
    if (originals) return runTurn(session, turnId, breakpoint = breakpoint, prepare = prepare)
    val source = session.committed.value
    val prepared = prepare(source)
    if (breakpoint != null) {
        val prefix = checkNotNull(breakpoint.prepareForResume(checkNotNull(prepared.resumeTarget)))
        session.update { it.upsertMessage(checkNotNull(it.replyNode).id, prefix) }
    }
    val chat = session.committed.value
    val target = replyTargetOf(chat, null)
    val row = session.beginReply(turnId, chat, target.nodeId, target.continuedMessageId)
    var steps = breakpoint?.stepCount ?: 0
    prepared.backend.run(target.history, object : TurnEventSink {
        override fun onProgress(progress: me.rerere.ai.agent.AgentProgress) = Unit
        override suspend fun onEvent(event: TurnEvent) {
            when (event) {
                is TurnEvent.PreviewUpdated -> session.showPreview(row, event.message)
                is TurnEvent.StepCheckpointed -> session.checkpoint(row, event.message) {
                    if ((it.stepCount ?: 0) > steps) {
                        steps = checkNotNull(it.stepCount)
                        prepared.onDurableStep(DurableStep.Response(it.id, it.id, null, it.lastUsage, it.windowKey))
                    } else prepared.onDurableStep(DurableStep.Result(it.id, null))
                }
                is TurnEvent.Finished -> {
                    check(event.reason == me.rerere.ai.agent.AgentFinishReason.Completed)
                    session.commitReply(row, event.message)
                    session.finishGeneration(row)
                }
                is TurnEvent.Retrying -> Unit
            }
        }
    })
    check(row.settled)
    return TurnOutcome.Completed
}

/** Only for the stored pre-v2 row format. A row mutation is not a turn or a tool execution. */
internal fun ConversationSession.commitReply(turn: ReplyTurn, message: UIMessage) =
    commitObservation(turn, message, true) { it.commitExecution(turn.nodeId, message) }

internal fun ConversationSession.interruptBaseline(turn: ReplyTurn, reason: AssistantStopReason): Boolean = synchronized(this) {
    if (runCatching { requireActiveReply(turn) }.isFailure) return false
    val current = committed.value.messageNodes.lastOrNull { it.id == turn.nodeId }?.currentMessage
        ?.takeIf { it.id == replyMessageId.value }
    val visible = preview.value?.message ?: current
    if (visible == null) turn.settled = true else commitReply(turn, visible.interruptedReply(current, reason))
    true
}

internal suspend fun ConversationSession.checkpoint(
    turn: ReplyTurn, message: UIMessage, onDurableStep: suspend (UIMessage) -> Unit = {},
) {
    currentCoroutineContext().ensureActive()
    commitObservation(turn, message, false) { it.commitExecution(turn.nodeId, message, false) }
    checkpoint(turn.nodeId, message, turn, onDurableStep)
}

internal suspend fun ConversationSession.checkpoint(
    nodeId: Uuid,
    message: UIMessage,
    turn: ReplyTurn? = null,
    onDurableStep: suspend (UIMessage) -> Unit = {},
) {
    val expectedIncarnation = incarnation
    fun validateTarget(conversation: Conversation) {
        if (turn != null) synchronized(this) { requireActiveReply(turn); check(replyMessageId.value == message.id) }
        check(message.id !in conversation.contextState.excludedMessages) { "Reply excluded" }
        check(incarnation == expectedIncarnation) { "Conversation replaced during checkpoint" }
        val node = checkNotNull(conversation.messageNodes.singleOrNull { it.id == nodeId }) {
            "Checkpoint target node changed"
        }
        val current = node.currentMessage
        // The complete execution record must match; only a transient request flag is not serialized.
        check(node.messages.count { it.id == message.id } == 1 &&
            current == message.copy(isSynthetic = current.isSynthetic)
        ) { "Checkpoint target message or selected branch changed" }
    }
    flush(ConversationWriteReason.CHECKPOINT, ::validateTarget)
    // This callback can synchronously flush one-time context state. Do not hold writeMutex.
    currentCoroutineContext().ensureActive()
    onDurableStep(message)
    currentCoroutineContext().ensureActive()
    validateTarget(committed.value)
}

/** The diagnostic audit marker changes only metadata. Queued and immediate sends share this path. */
internal fun QueuedMessage.asUserMessage() = UIMessage(
    role = MessageRole.USER,
    parts = if (isDelegated) parts.markDebugSource() else parts,
)
