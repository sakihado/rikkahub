package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.model.LocalReview
import me.rerere.rikkahub.data.model.CallDecision
import me.rerere.rikkahub.data.ai.changeCandidate
import me.rerere.ai.ui.UIMessagePart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.AgentExecution
import me.rerere.ai.agent.OriginalCheckpoint
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.rikkahub.data.ai.selectStep
import me.rerere.rikkahub.data.ai.canResumeOriginal
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.model.execution
import me.rerere.ai.agent.AgentProgress
import me.rerere.ai.agent.RetryAttempt
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ResumeTarget
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.withToolApproval
import me.rerere.rikkahub.data.model.replyNode
import me.rerere.rikkahub.service.acp.AcpPermission
import kotlin.uuid.Uuid

/** Structured events emitted by a [TurnBackend] and sequentially reduced into [ConversationSession]. */
sealed interface TurnEvent {
    data class PreviewUpdated(val message: UIMessage) : TurnEvent

    /** Synchronous write-ahead persistence barrier; must commit before returning to the backend. */
    class StepCheckpointed private constructor(
        private val observation: UIMessage?, val originals: OriginalCheckpoint?,
    ) : TurnEvent {
        constructor(message: UIMessage) : this(message, null)
        constructor(facts: OriginalCheckpoint) : this(null, facts)
        val message get() = checkNotNull(observation)
    }

    data class RemotePermission(val request: AcpPermission?) : TurnEvent

    data class Retrying(val attempt: RetryAttempt) : TurnEvent

    data class Finished(
        val message: UIMessage,
        val reason: AgentFinishReason,
        val availableToolNames: Set<String> = emptySet(),
    ) : TurnEvent
}

interface TurnEventSink {
    val execution: AgentExecution? get() = null
    fun onProgress(progress: AgentProgress) {}
    suspend fun onEvent(event: TurnEvent)
}

fun interface TurnBackend {
    suspend fun run(messages: List<UIMessage>, sink: TurnEventSink)
}

sealed interface TurnOutcome {
    sealed interface Settled : TurnOutcome
    data object Completed : Settled
    data class AwaitingApproval(val approvalIds: Set<String>) : Settled
    data object StepLimitReached : Settled
    data object Truncated : Settled
    data object Paused : Settled
    data class Cancelled(val stage: String) : TurnOutcome
    data class Failed(
        val error: Throwable,
        val stage: String,
        val resumeMessageId: Uuid? = null,
        val generationSaved: Boolean = false,
    ) : TurnOutcome {
        fun terminal(turnId: String) = TurnFailure(turnId, stage, resumeMessageId, generationSaved)
    }
}

internal fun AgentFinishReason.toTurnOutcome(): TurnOutcome.Settled = when (this) {
    AgentFinishReason.Completed -> TurnOutcome.Completed
    is AgentFinishReason.AwaitingApproval -> TurnOutcome.AwaitingApproval(approvalIds)
    AgentFinishReason.StepLimitReached -> TurnOutcome.StepLimitReached
    AgentFinishReason.Truncated -> TurnOutcome.Truncated
    AgentFinishReason.Paused -> TurnOutcome.Paused
}

internal fun TurnOutcome.Settled.debugExecution(): DebugExecution = when (this) {
    TurnOutcome.Completed -> DebugExecution.COMPLETED
    is TurnOutcome.AwaitingApproval -> DebugExecution.WAITING_APPROVAL
    TurnOutcome.Truncated -> DebugExecution.TRUNCATED
    TurnOutcome.StepLimitReached -> DebugExecution.STEP_LIMIT
    TurnOutcome.Paused -> DebugExecution.RUNNING
}

internal fun TurnOutcome.Settled.debugStage(): String =
    if (this == TurnOutcome.Paused) "paused" else debugExecution().name.lowercase()

/** Receipt of the exact v2 fact acknowledged by the session. Remote observations have no local step. */
internal sealed interface DurableStep {
    val replyId: Uuid

    class Response(
        override val replyId: Uuid,
        val id: Uuid,
        val stepId: Uuid?,
        val lastUsage: me.rerere.ai.core.TokenUsage?,
        val windowKey: String?,
    ) : DurableStep

    class Result(override val replyId: Uuid, val callId: Uuid?) : DurableStep
}

internal class PreparedTurn(
    val backend: TurnBackend,
    val senderName: String = "",
    val resumeTarget: ResumeTarget? = null,
    val reasoning: me.rerere.ai.provider.ReasoningOptions? = null,
    val onDurableStep: suspend (DurableStep) -> Unit = {},
    val onRemoteCheckpoint: suspend () -> Unit = {},
    val onCompleted: suspend (Conversation) -> Unit = {},
    val approvalHandler: TurnApprovalHandler = NoOpTurnApprovalHandler,
    val diagnostic: Boolean = false,
    val search: SearchPlan? = null,
)

internal interface TurnApprovalHandler {
    fun shouldIntercept(reason: AgentFinishReason, availableToolNames: Set<String>): Boolean = false

    suspend fun prepareReview(tool: UIMessagePart.Tool): UIMessagePart.Tool = tool

    suspend fun tryAutoResolve(session: ConversationSession, tools: List<UIMessagePart.Tool>): Boolean = false
}

/** Intercept only still-owned declarations. Never diff a mutable UI copy to infer approval. */
private suspend fun TurnApprovalHandler.reviewOriginals(session: ConversationSession): Boolean {
    val initial = session.claimReply()
    val approved = initial.snapshot.pendingToolCalls.mapNotNull { tool ->
        val prepared = prepareReview(tool)
        if (prepared === tool) return@mapNotNull null
        val review = LocalReview(Uuid.parse(tool.approvalId), checkNotNull(prepared.metadata))
        val rejection = (prepared.approvalState as? ToolApprovalState.Denied)?.let { CallDecision(review.callId, it) }
        listOfNotNull(review, rejection)
    }.flatten()
    if (approved.isEmpty()) return false
    session.update { chat ->
        check(initial.current(session))
        chat.changeCandidate(initial.node.id) { it.append(*approved.toTypedArray()) }
    }
    val pending = session.committed.value.pendingToolCalls
    return pending.isEmpty() || tryAutoResolve(session, pending)
}

internal object NoOpTurnApprovalHandler : TurnApprovalHandler

internal interface TurnCallbacks {
    fun onTurnAccepted(turnId: String, stage: String) {}
    fun onProgress(turnId: String, progress: AgentProgress, stage: String) {}
    fun onPreview(turnId: String, message: UIMessage, senderName: String) {}
    fun onRetrying(turnId: String, attempt: RetryAttempt) {}
    fun onBackendReturned(turnId: String, reason: AgentFinishReason) {}
    suspend fun onGenerationSaved(turnId: String, finished: Conversation, senderName: String) {}
    fun onAuxiliaryFailure(turnId: String, operation: String, error: Exception) {}
    fun onGenerationAborted(turnId: String, senderName: String) {}
    fun onOutcome(turnId: String, outcome: TurnOutcome, generatedReplyId: Uuid?) {}
}

internal object NoOpTurnCallbacks : TurnCallbacks

/** Single-turn reply target: history sent to the backend and the node receiving the assistant reply. */
internal class ReplyTarget(
    val history: List<UIMessage>,
    val nodeId: Uuid,
    val continuedMessageId: Uuid? = history.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.id,
)

internal fun replyTargetOf(conversation: Conversation, regenerateNodeId: Uuid?): ReplyTarget {
    val nodes = conversation.messageNodes
    if (regenerateNodeId == null) {
        val owner = conversation.replyNode
        if (owner != null) {
            val end = nodes.indexOfLast { it.id == owner.id }
            return ReplyTarget(nodes.take(end + 1).map { it.currentMessage }, owner.id)
        }
    }
    if (regenerateNodeId != null) {
        val index = nodes.indexOfFirst { it.id == regenerateNodeId }
        check(index != -1) { "Message node $regenerateNodeId not found" }
        return ReplyTarget(conversation.currentMessages.take(index), regenerateNodeId, continuedMessageId = null)
    }
    val history = conversation.currentMessages
    val nodeId = when {
        history.lastOrNull()?.role == MessageRole.ASSISTANT -> nodes[history.lastIndex].id
        else -> Uuid.random()
    }
    return ReplyTarget(history, nodeId)
}

/**
 * Per-turn single execution host.
 *
 * Reduces structured [TurnEvent]s sequentially into [ConversationSession]:
 * `beginReply -> showPreview -> checkpoint / observeReply -> finishGeneration`.
 */
internal class TurnEngine(
    private val onTerminal: (ConversationSession, Uuid, TurnOutcome) -> Unit = { _, _, _ -> },
) {
    suspend fun runTurn(
        session: ConversationSession,
        turnId: String,
        regenerateNodeId: Uuid? = null,
        breakpoint: UIMessage? = null,
        claim: ReplyClaim? = null,
        confirmed: Conversation? = null,
        beforeBegin: suspend () -> Unit = {},
        callbacks: TurnCallbacks = NoOpTurnCallbacks,
        prepare: suspend (conversation: Conversation) -> PreparedTurn,
    ): TurnOutcome {
        val owner = session.jobToken
        var stage = "context"
        var generatedReplyId: Uuid? = null
        var active: ReplyTurn? = null
        var senderName = ""
        var savedInFinally = false
        var terminalPublished = false
        // A durable result must not re-enter failure settlement through one of its observers.
        fun secondary(operation: String, error: Exception) {
            try { callbacks.onAuxiliaryFailure(turnId, operation, error) } catch (_: Exception) { /* observational */ }
        }
        fun publish(outcome: TurnOutcome) {
            try { callbacks.onOutcome(turnId, outcome, generatedReplyId) }
            catch (error: Exception) { secondary("outcome", error) }
        }
        fun abort() {
            try { callbacks.onGenerationAborted(turnId, senderName) }
            catch (error: Exception) { secondary("abort", error) }
        }
        fun publishTerminal(outcome: TurnOutcome) {
            if (terminalPublished || regenerateNodeId != null || outcome is TurnOutcome.AwaitingApproval ||
                outcome == TurnOutcome.Paused) return
            val opening = active?.target?.let { site ->
                session.committed.value.messageNodes.getOrNull(site.run.position)?.selectedCandidate
                    ?.takeIf { it.id == site.replyId && it.execution == site.run }?.questionId
            } ?: if (active?.target == null) confirmed?.messageNodes?.lastOrNull()?.selectedId else null
            if (opening == null) return
            terminalPublished = true
            try { onTerminal(session, opening, outcome) }
            catch (error: Exception) { secondary("report", error) }
        }
        callbacks.onTurnAccepted(turnId, stage)
        session.resetReplyId(breakpoint?.id ?: claim?.message?.id)
        try {
            beforeBegin()
            check(claim == null || (regenerateNodeId == null && claim.current(session))) { "Reply changed before continuation" }
            val conversation: Conversation
            val continuation: PreparedTurn?
            if (breakpoint == null) {
                continuation = null
                conversation = session.update { latest ->
                    check(confirmed == null || latest.messageNodes == confirmed.messageNodes) { "Regeneration target changed" }
                    if (claim != null) {
                        check(claim.current(session) && !latest.isAwaitingToolApproval) { "Approval target changed" }
                        return@update latest.copy(chatSuggestions = emptyList())
                    }
                    latest.copy(chatSuggestions = emptyList())
                }
            } else {
                // Bind once, before changing the stopped reply. Setup may suspend or fail;
                // recheck the selected branch and preserve concurrent edits to other fields.
                val binding = claim ?: session.claimReply()
                val start = binding.snapshot
                check(regenerateNodeId == null && start.config?.acp == null &&
                    binding.message == breakpoint) { "Resume target changed" }
                start.requireIncludedReply(breakpoint.id)
                continuation = prepare(start)
                checkNotNull(continuation.resumeTarget)
                check(binding.current(session)) { "Resume target changed" }
                conversation = session.committed.value
                session.flush()
                check(session.baseVersion == binding.version && conversation.sameReplyBase(session.committed.value, breakpoint.id)) {
                    "Resume target changed during write"
                }
                session.committed.value.requireIncludedReply(breakpoint.id)
            }

            var target = replyTargetOf(conversation, regenerateNodeId)
            active = synchronized(session) {
                if (claim != null) check(session.baseVersion == claim.version) { "Reply selection changed" }
                session.beginReply(turnId, conversation, target.nodeId, target.continuedMessageId)
            }
            val prepared = continuation ?: prepare(conversation)
            senderName = prepared.senderName

            var finishReason: AgentFinishReason? = null
            try {
                while (true) {
                    val reply = checkNotNull(active)
                    val replyNodeId = reply.nodeId
                    var answeredAutomatically = false
                    val original = if (conversation.config?.acp == null) {
                        val site = session.reserveOriginal(reply, target.continuedMessageId,
                            checkNotNull(prepared.resumeTarget).source, claim != null && breakpoint == null, breakpoint != null,
                            prepared.reasoning, prepared.diagnostic, prepared.search)
                        session.flush(ConversationWriteReason.CHECKPOINT, { session.currentOriginal(reply) })
                        object : AgentExecution {
                            override val start = site.run
                            override val replyId = site.replyId
                            private fun node() = session.currentOriginal(reply).messageNodes[start.position]
                            override fun candidate() = checkNotNull(node().selectedCandidate)
                            override suspend fun selectInput() = session.stepSnapshot(reply).selectStep(site)
                            override fun display() = node().currentMessage
                            override fun onStepState(stepId: Uuid?, selectedIds: Set<Uuid>, sending: Boolean) =
                                session.setSupplementStep(reply, stepId, selectedIds, sending)
                        }
                    } else null
                    val sink = object : TurnEventSink {
                        override val execution = original
                        override fun onProgress(progress: AgentProgress) {
                            stage = progress.name.lowercase()
                            callbacks.onProgress(turnId, progress, stage)
                        }

                        override suspend fun onEvent(event: TurnEvent) {
                            when (event) {
                                is TurnEvent.PreviewUpdated -> {
                                    session.processingStatus.value = null
                                    session.showPreview(reply, event.message)
                                    callbacks.onPreview(turnId, event.message, senderName)
                                }

                                is TurnEvent.StepCheckpointed -> {
                                    if (original != null) {
                                        session.checkpoint(reply, checkNotNull(event.originals), prepared.onDurableStep)
                                    } else session.checkpointRemote(reply, event.message, prepared.onRemoteCheckpoint)
                                }

                                is TurnEvent.RemotePermission -> session.offerPermission(reply, event.request)

                                is TurnEvent.Retrying -> {
                                    callbacks.onRetrying(turnId, event.attempt)
                                }

                                is TurnEvent.Finished -> {
                                    callbacks.onBackendReturned(turnId, event.reason)
                                    generatedReplyId = event.message.id
                                    finishReason = event.reason
                                    if (original != null) {
                                        check(event.message.id == original.replyId)
                                        session.settleOriginal(reply, checkNotNull(event.message.stopReason))
                                        val approvalHandler = prepared.approvalHandler
                                        if (approvalHandler.shouldIntercept(event.reason, event.availableToolNames)) {
                                            answeredAutomatically = approvalHandler.reviewOriginals(session)
                                        }
                                        return
                                    }
                                    session.observeReply(reply, event.message, terminal = true)
                                }
                            }
                        }
                    }
                    session.requireActiveReply(reply)
                    prepared.backend.run(target.history, sink)
                    if (answeredAutomatically && !session.committed.value.isAwaitingToolApproval) {
                        val latest = session.committed.value
                        val index = latest.messageNodes.indexOfFirst { it.id == replyNodeId }
                        check(index >= 0 && latest.replyNode?.id == replyNodeId &&
                            latest.messageNodes[index].currentMessage.id == generatedReplyId)
                        latest.requireIncludedReply(checkNotNull(generatedReplyId))
                        target = ReplyTarget(latest.currentMessages.take(index + 1), replyNodeId)
                        active = session.beginReply(turnId, latest, replyNodeId, target.continuedMessageId)
                        finishReason = null
                        continue
                    }
                    break
                }
            } catch (e: Throwable) {
                val reason = if (e is CancellationException) AssistantStopReason.CANCELLED else AssistantStopReason.ERROR
                session.interruptReply(checkNotNull(active), reason)
                throw e
            } finally {
                withContext(NonCancellable) {
                    session.processingStatus.value = null
                    val finished = session.finishGeneration(checkNotNull(active))
                    savedInFinally = true
                    try { callbacks.onGenerationSaved(turnId, finished, senderName) }
                    catch (error: Exception) { secondary("notification", error) }
                }
            }

            val outcome = checkNotNull(finishReason).toTurnOutcome()
            if (outcome == TurnOutcome.StepLimitReached || outcome == TurnOutcome.Truncated) session.inbox.pause()
            publishTerminal(outcome)
            publish(outcome)
            if (outcome == TurnOutcome.Completed) {
                try { prepared.onCompleted(session.committed.value) }
                catch (error: Exception) { secondary("follow_up", error) }
            }
            return outcome
        } catch (e: CancellationException) {
            publish(TurnOutcome.Cancelled(stage))
            withContext(NonCancellable) {
                try {
                    session.persistInterruption(active, AssistantStopReason.CANCELLED)
                    // Explicit Stop has already detached the assignment. A different kind
                    // of interruption may report only a confirmed cancellation.
                    publishTerminal(TurnOutcome.Cancelled(stage))
                } catch (_: Exception) {
                }
            }
            abort()
            throw e
        } catch (e: Throwable) {
            if (e !is Exception && e !is OutOfMemoryError) throw e
            if (!savedInFinally) abort()
            session.inbox.pause()
            try {
                session.persistInterruption(active, AssistantStopReason.ERROR)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
            }
            val latest = session.committed.value
            val tail = latest.replyNode?.currentMessage
            val resumeId = if (e is Exception && latest.config?.acp == null) {
                tail?.takeIf {
                    it.id == session.replyMessageId.value && it.id !in latest.contextState.excludedMessages &&
                        latest.replyNode?.selectedCandidate?.canResumeOriginal() == true
                }?.id
            } else {
                null
            }
            val failed = TurnOutcome.Failed(e, stage, resumeId, savedInFinally)
            session.recordFailure(owner, failed.terminal(turnId))
            publishTerminal(failed)
            publish(failed)
            return failed
        }
    }

    /**
     * Persists a user approval/denial decision on the active branch's pending tool call and
     * triggers [continueTurn] only for this exact reply after all its pending calls are decided.
     */
    suspend fun resolveToolApproval(
        session: ConversationSession,
        toolCallId: String,
        decision: ToolApprovalState,
        canDecide: (Conversation) -> Boolean = { true },
        continueTurn: suspend (ReplyClaim) -> Unit,
    ): Boolean {
        val claim = synchronized(session) {
            session.tryUpdate { it.takeIf(canDecide)?.withToolApproval(toolCallId, decision) } ?: return false
            session.claimReply()
        }
        session.flush()
        if (!claim.current(session)) return false
        if (!claim.snapshot.isAwaitingToolApproval) continueTurn(claim)
        return true
    }
}

/** A continued reply reuses its id. Exclusion would hide both the prefix and every new result. */
private fun Conversation.requireIncludedReply(id: Uuid) {
    check(id !in contextState.excludedMessages) { "这条回复已被排除，请先将它重新纳入上下文再继续。" }
}

// Setup may fail before the backend collector (and its inner finally) is entered.
internal suspend fun ConversationSession.persistInterruption(
    turn: ReplyTurn?,
    reason: AssistantStopReason,
) {
    if (turn != null) {
        if (interruptReply(turn, reason)) finishGeneration(turn)
    }
}
