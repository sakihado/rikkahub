package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.AuxiliaryRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.withTranslation
import java.util.Locale
import kotlin.uuid.Uuid

internal interface PostTurnHost {
    suspend fun titleRequest(force: Boolean): AuxiliaryRequest?
    suspend fun suggestionRequest(): AuxiliaryRequest?
    suspend fun translationRequest(): AuxiliaryRequest

    suspend fun requestTitle(request: AuxiliaryRequest, conversation: Conversation): String
    suspend fun persistTitle(conversationId: Uuid, title: String)
    fun onTitleError(conversationId: Uuid, error: Throwable)

    suspend fun requestSuggestions(request: AuxiliaryRequest, conversation: Conversation): List<String>?
    suspend fun persistSuggestions(conversationId: Uuid, suggestions: List<String>)

    fun translatingPlaceholder(): String
    fun streamTranslation(
        request: AuxiliaryRequest,
        sourceText: String,
        targetLanguage: Locale,
        onPartial: (String) -> Unit,
    ): Flow<*>
    fun onTranslationError(conversationId: Uuid, error: Throwable)

    fun scheduleMemoryOnTurnFinished(conversation: Conversation)
    fun notifyMemoryConversationLeft(conversationId: Uuid)
    suspend fun notifyMemoryConversationForked(conversation: Conversation)
}

/**
 * Owns post-generation and message-level auxiliary AI tasks:
 * auto-title generation, chat suggestions, memory consolidation scheduling, and translation.
 *
 * Writes column-level metadata under [ConversationSession.updateMetadata] bound to `incarnation`
 * so concurrent turns, streaming previews, or deleted sessions are never overwritten.
 */
internal class PostTurnCoordinator(
    private val scope: CoroutineScope,
    private val host: PostTurnHost,
    private val sessions: ConversationSessionManager,
    private val initialize: suspend (ConversationSession) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    fun onTurnCompleted(
        conversationId: Uuid, enableMemory: Boolean, committed: Conversation, onlyTarget: String?,
    ) {
        // A fast-model preference is not authorization to share collaboration material.
        // Bind both optional tasks to the completed branch and its actual main request key.
        val source = MetadataSource(committed, onlyTarget)
        sessions.launchWithSession(conversationId) { generateTitle(conversationId, force = false, source) }
        sessions.launchWithSession(conversationId) { generateSuggestion(conversationId, source) }
        if (enableMemory) {
            host.scheduleMemoryOnTurnFinished(committed)
        }
    }

    fun onSessionRemoved(conversationId: Uuid) {
        host.notifyMemoryConversationLeft(conversationId)
    }

    suspend fun onConversationForked(fork: Conversation) {
        host.notifyMemoryConversationForked(fork)
    }

    private class MetadataSource(val committed: Conversation, val onlyTarget: String?) {
        fun allows(chat: Conversation, request: AuxiliaryRequest): Boolean =
            committed.messageNodes == chat.messageNodes && (onlyTarget == null || request.target?.requestKey == onlyTarget)
    }

    suspend fun generateTitle(conversationId: Uuid, force: Boolean = false) = generateTitle(conversationId, force, null)

    private suspend fun generateTitle(
        conversationId: Uuid, force: Boolean, source: MetadataSource?,
    ): Unit = withContext(ioDispatcher) {
        sessions.withSession(conversationId) { session ->
            initialize(session)
            val incarnation = session.incarnation
            val conversation = session.committed.value
            if (!force && conversation.title.isNotBlank()) return@withSession

            val request = host.titleRequest(force) ?: return@withSession
            if (source != null && !source.allows(conversation, request)) return@withSession
            runCatching {
                val title = host.requestTitle(request, conversation)
                session.setTitle(title, incarnation, conversation) { host.persistTitle(conversationId, it) }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                error.printStackTrace()
                host.onTitleError(conversationId, error)
            }
        }
    }

    private suspend fun generateSuggestion(conversationId: Uuid, source: MetadataSource): Unit = withContext(ioDispatcher) {
        sessions.withSession(conversationId) { session ->
            runCatching {
                val request = host.suggestionRequest() ?: return@runCatching

                initialize(session)
                val incarnation = session.incarnation
                val conversation = session.committed.value
                if (!source.allows(conversation, request)) return@runCatching
                val suggestions = host.requestSuggestions(request, conversation)
                    ?: return@runCatching

                session.setSuggestions(suggestions, incarnation, conversation) { host.persistSuggestions(conversationId, it) }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                error.printStackTrace()
            }
        }
    }

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale,
    ): Job = scope.launch(ioDispatcher) {
        sessions.withSession(conversationId) { session ->
            try {
                initialize(session)
                val request = host.translationRequest()
                val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()
                if (messageText.isBlank()) return@withSession

                val loadingText = host.translatingPlaceholder()
                session.update { it.withTranslation(message.id, loadingText) }

                host.streamTranslation(
                    request = request,
                    sourceText = messageText,
                    targetLanguage = targetLanguage,
                ) { translatedText ->
                    session.update { it.withTranslation(message.id, translatedText) }
                }.collect()

                session.flush()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (session.isInitialized) {
                    session.update { it.withTranslation(message.id, null) }
                }
                host.onTranslationError(conversationId, e)
            }
        }
    }
}
