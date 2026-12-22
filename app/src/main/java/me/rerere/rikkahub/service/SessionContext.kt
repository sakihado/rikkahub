package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.ai.context.ContextTrace
import me.rerere.rikkahub.data.ai.context.elapsed
import me.rerere.rikkahub.data.model.RetainOnce
import me.rerere.rikkahub.data.model.withRecord
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextManager
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.PreparedModelRequest
import me.rerere.rikkahub.data.ai.context.RequestBudget
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.model.ConversationContext
import java.util.Locale

/** Adapter between a single writer session and the transactional, session-independent planner. */
internal class SessionContext(
    private val session: ConversationSession,
    turn: ChatTurnContext,
    factory: ChatRequestFactory,
    private val compressing: String,
    private val onPrepared: (StepRequest, RequestBudget, ContextHistory) -> Unit = { _, _, _ -> },
    private val trace: ContextTrace = { _, _ -> },
) {
    private var pending = emptySet<RetainOnce>()
    private var previousSteps = 0
    private val manager = ContextManager(turn.providerSetting, trace) { source, instructions ->
        session.processingStatus.value = compressing
        try {
            factory.generateCompressionSummary(
                turn, source.render(), buildCompressPrompt(instructions, Locale.getDefault().displayName), trace,
            )
        } finally {
            session.processingStatus.value = null
        }
    }

    suspend fun prepare(
        messages: List<UIMessage>,
        project: suspend (ContextProjection) -> PreparedModelRequest,
    ): StepRequest {
        val history = ContextHistory(messages, session.committed.value.contextState)
        val prepared = try {
            manager.prepare(history, { trace("fallback", 1) }, project)
        } catch (e: Exception) {
            trace(if (e is CancellationException) "cancelled" else "blocked", 1)
            throw e
        }
        currentCoroutineContext().ensureActive()
        check(history.matches(session.committed.value)) { "Conversation changed before dispatch" }
        val result = prepared.record?.let { record ->
            prepared.state.withRecord(record)
        } ?: prepared.state
        if (result != history.state) {
            val start = System.nanoTime()
            session.commitContext(history, result, reason = ConversationWriteReason.CHECKPOINT)
            trace("commit_ms", elapsed(start).toInt())
        }
        val live = ContextHistory(messages, result)
        pending = live.liveRetain.filterTo(mutableSetOf()) { once ->
            live.units(once.source.messageId).any { it.temporary &&
                (if (once.source.index == -1) it.part is me.rerere.ai.ui.UIMessagePart.Text else it.index == once.source.index) }
        }
        previousSteps = messages.lastOrNull()?.takeIf { it.role == me.rerere.ai.core.MessageRole.ASSISTANT }?.stepCount ?: 0
        onPrepared(prepared.request, prepared.budget, live)
        return prepared.request
    }

    /** Only a completed provider step increases stepCount; not a preview, notice or execution checkpoint. */
    suspend fun onDurableStep(message: UIMessage) {
        if ((message.stepCount ?: 0) <= previousSteps) return
        previousSteps = message.stepCount ?: 0
        message.lastUsage?.promptTokens?.let { trace("provider_input", it) }
        if (pending.isEmpty()) return
        val history = ContextHistory(session.committed.value)
        val used = pending.intersect(history.liveRetain.toSet())
        if (used.isNotEmpty()) {
            session.commitContext(
                history, history.state.copy(retain = history.state.retain - used),
                reason = ConversationWriteReason.CHECKPOINT,
            )
        }
        pending = emptySet()
    }

    suspend fun compact(keep: Int, instructions: String) {
        val history = ContextHistory(session.committed.value)
        val result = manager.compact(history, keep, instructions)
        session.commitContext(history, result.state, clearSuggestions = true)
    }
}

internal suspend fun ConversationSession.commitContext(
    source: ContextHistory,
    result: ConversationContext,
    clearSuggestions: Boolean = false,
    requireIdle: Boolean = false,
    reason: ConversationWriteReason = ConversationWriteReason.USER_EDIT,
) {
    currentCoroutineContext().ensureActive()
    val updated = update { latest ->
        if (requireIdle) check(getJob() == null && source.original.size == latest.messageNodes.size) { "会话正在生成或已变化" }
        check(source.matches(latest)) { "Conversation changed during context preparation" }
        latest.copy(
            contextState = result.copy(policy = latest.contextState.policy),
            chatSuggestions = if (clearSuggestions) emptyList() else latest.chatSuggestions,
        )
    }
    try {
        flush(reason)
    } catch (error: Exception) {
        tryUpdate { latest ->
            if (latest.contextState != updated.contextState) null else latest.copy(contextState = source.state)
        }
        throw error
    }
}
