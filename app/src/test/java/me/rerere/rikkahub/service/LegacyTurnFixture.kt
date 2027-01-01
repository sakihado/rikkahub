package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.prepareForResume
import me.rerere.ai.ui.canContinueFromBreakpoint
import me.rerere.rikkahub.data.model.*
import kotlin.uuid.Uuid

/** Frozen pre-cutover driver for protocol comparisons only. No database, application or live session
 * selects this representation. The v2 controls always enter the production TurnEngine. */
internal suspend fun TurnEngine.runBaseline(
    session: ConversationSession,
    turnId: String,
    regenerateNodeId: Uuid? = null,
    breakpoint: UIMessage? = null,
    claim: ReplyClaim? = null,
    originals: Boolean = false,
    callbacks: TurnCallbacks = NoOpTurnCallbacks,
    prepare: suspend (Conversation) -> PreparedTurn,
): TurnOutcome {
    if (originals) return runTurn(session, turnId, regenerateNodeId, breakpoint, claim, callbacks = callbacks, prepare = prepare)
    session.resetReplyId(breakpoint?.id ?: claim?.message?.id)
    var active: ReplyTurn? = null
    var resuming: UIMessage? = null
    var generated: Uuid? = null
    var stage = "context"
    suspend fun interrupt(reason: AssistantStopReason) {
        val turn = active
        if (turn != null) {
            if (session.interruptBaseline(turn, reason)) session.finishGeneration(turn)
        } else if (resuming != null) {
            session.tryUpdate { chat ->
                val node = chat.replyNode ?: return@tryUpdate null
                val row = node.currentMessage
                if (row != resuming || row.stopReason != AssistantStopReason.RUNNING) return@tryUpdate null
                chat.upsertMessage(node.id, row.interruptedReply(row, reason))
            }?.let { session.flush() }
        }
    }
    try {
        check(claim == null || claim.current(session))
        val prepared = if (breakpoint != null) {
            val binding = session.claimReply()
            check(binding.message == breakpoint)
            check(breakpoint.id !in binding.snapshot.contextState.excludedMessages) { "这条回复已被排除，请先将它重新纳入上下文再继续。" }
            val continuation = prepare(binding.snapshot)
            val chat = session.update { latest ->
                check(binding.current(session))
                val prefix = checkNotNull(breakpoint.prepareForResume(checkNotNull(continuation.resumeTarget)))
                latest.upsertMessage(binding.node.id, prefix).copy(chatSuggestions = emptyList())
            }
            resuming = checkNotNull(chat.replyNode).currentMessage
            session.flush()
            check(session.baseVersion == binding.version && chat.sameReplyBase(session.committed.value, breakpoint.id))
            val pending = resuming.getTools().filter { it.isPending }
            if (pending.isNotEmpty()) return TurnOutcome.AwaitingApproval(pending.mapTo(linkedSetOf()) { it.approvalId })
            continuation
        } else {
            session.update { latest ->
                val base = latest.copy(chatSuggestions = emptyList())
                if (claim != null || regenerateNodeId == null && base.replyNode != null) base
                else base.closeAbandonedCalls(base.messageNodes.indexOfFirst { it.id == regenerateNodeId }.takeIf { it >= 0 }
                    ?: base.messageNodes.size)
            }
            null
        }
        val chat = session.committed.value
        val target = replyTargetOf(chat, regenerateNodeId)
        val turn = session.beginReply(turnId, chat, target.nodeId, target.continuedMessageId)
        active = turn
        val plan = prepared ?: prepare(chat)
        var result: TurnOutcome? = null
        var steps = target.history.lastOrNull()?.takeIf { it.id == target.continuedMessageId }?.stepCount ?: 0
        try {
            if (target.continuedMessageId != null) plan.resumeTarget?.requireOwnership(target.history.last())
            plan.backend.run(target.history, object : TurnEventSink {
                override fun onProgress(progress: me.rerere.ai.agent.AgentProgress) { stage = progress.name.lowercase() }
                override suspend fun onEvent(event: TurnEvent) {
                    when (event) {
                        is TurnEvent.PreviewUpdated -> session.showPreview(turn, event.message)
                        is TurnEvent.StepCheckpointed -> session.checkpoint(turn, event.message) { row ->
                            // Only the frozen aggregate driver lacks v2 response / call identity.
                            if ((row.stepCount ?: 0) > steps) {
                                steps = checkNotNull(row.stepCount)
                                plan.onDurableStep(DurableStep.Response(row.id, row.id, null, row.lastUsage, row.windowKey))
                            } else plan.onDurableStep(DurableStep.Result(row.id, null))
                        }
                        is TurnEvent.Finished -> {
                            generated = event.message.id
                            session.commitReply(turn, event.message.finishReasoning())
                            result = event.reason.toTurnOutcome()
                        }
                        else -> Unit
                    }
                }
            })
        } catch (e: Throwable) {
            session.interruptBaseline(turn, if (e is CancellationException) AssistantStopReason.CANCELLED else AssistantStopReason.ERROR)
            throw e
        } finally {
            session.finishGeneration(turn)
        }
        val outcome = checkNotNull(result)
        callbacks.onOutcome(turnId, outcome, generated)
        if (outcome == TurnOutcome.StepLimitReached || outcome == TurnOutcome.Truncated) session.inbox.pause()
        if (outcome == TurnOutcome.Completed) plan.onCompleted(session.committed.value)
        return outcome
    } catch (e: CancellationException) {
        callbacks.onOutcome(turnId, TurnOutcome.Cancelled(stage), generated)
        withContext(NonCancellable) { interrupt(AssistantStopReason.CANCELLED) }
        throw e
    } catch (e: Exception) {
        session.inbox.pause()
        interrupt(AssistantStopReason.ERROR)
        val resume = session.committed.value.replyNode?.currentMessage?.takeIf {
            it.id == session.replyMessageId.value && it.id !in session.committed.value.contextState.excludedMessages &&
                it.canContinueFromBreakpoint(includePending = true)
        }
        return TurnOutcome.Failed(e, stage, resume?.id)
    }
}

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

internal suspend fun ConversationSession.commitBaselineInput(queued: QueuedMessage) {
    tryUpdate { it.cancelInterruptedTools() }
    flush()
    update { it.copy(messageNodes = it.messageNodes + queued.asUserMessage().toMessageNode()) }
    flush()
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
