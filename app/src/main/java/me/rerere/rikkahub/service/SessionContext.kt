package me.rerere.rikkahub.service

import android.util.Log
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
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.model.ConversationContext
import java.util.Locale

/** Adapter between a single writer session and the transactional, session-independent planner. */
internal class SessionContext(
    private val session: ConversationSession,
    turn: ChatTurnContext,
    factory: ChatRequestFactory,
    private val compressing: String,
) {
    private val manager = ContextManager(turn.providerSetting) { source, instructions ->
        session.processingStatus.value = compressing
        try {
            factory.generateCompressionSummary(
                turn, source.render(), buildCompressPrompt(instructions, Locale.getDefault().displayName),
            )
        } finally {
            session.processingStatus.value = null
        }
    }

    suspend fun prepare(
        messages: List<UIMessage>,
        project: suspend (ContextProjection) -> PreparedModelRequest,
    ): StepRequest {
        val history = ContextHistory(messages, session.state.value.contextState)
        val prepared = manager.prepare(history, { error -> Log.w("SessionContext", "Handoff skipped", error) }, project)
        if (prepared.state != history.state) session.commitContext(history, prepared.state)
        return prepared.request
    }

    suspend fun compact(keep: Int, instructions: String) {
        val history = ContextHistory(session.state.value)
        val result = manager.compact(history, keep, instructions)
        session.commitContext(history, result.state, clearSuggestions = true)
    }
}

internal suspend fun ConversationSession.commitContext(
    source: ContextHistory,
    result: ConversationContext,
    clearSuggestions: Boolean = false,
) {
    currentCoroutineContext().ensureActive()
    update { latest ->
        check(source.matches(latest)) { "Conversation changed during context preparation" }
        latest.copy(
            contextState = result.copy(policy = latest.contextState.policy),
            chatSuggestions = if (clearSuggestions) emptyList() else latest.chatSuggestions,
        )
    }
    flush()
}
