package me.rerere.rikkahub.service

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
import me.rerere.rikkahub.data.ai.AuxiliaryRequest
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.withTranslation
import java.util.Locale
import kotlin.uuid.Uuid

interface PostTurnHost {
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

private class ObsoleteMetadata : IllegalStateException("Metadata input is no longer current")

/** The committed input to the fast model. Pinning and folder moves do not change it.
 * Suggestions also remain valid when the title changes (including by the sibling request). */
internal class MetadataSource(
    val conversation: Conversation,
    private val onlyTarget: String?,
    private val forTitle: Boolean,
) {
    fun matches(current: Conversation): Boolean =
        (!forTitle || current.title == conversation.title) &&
            current.messageNodes == conversation.messageNodes &&
            current.contextState.excludedMessages == conversation.contextState.excludedMessages

    /** Recheck after settings load and on every actual send. Never retarget the request
     * to newer messages or substitute a different destination for protected material. */
    suspend fun <T> generate(
        session: ConversationSession,
        incarnation: Int,
        request: AuxiliaryRequest,
        send: suspend (AuxiliaryRequest, Conversation) -> T?,
    ): T? {
        if (onlyTarget != null && request.target?.requestKey != onlyTarget) return null
        fun current() = !session.deleted && session.incarnation == incarnation && matches(session.committed.value)
        if (!current()) return null
        val bound = request.guardedBy { if (!current()) throw ObsoleteMetadata() }
        return try {
            send(bound, conversation)
        } catch (error: Exception) {
            // A refused account retry can surface the original 401. Don't suppress real
            // cancellation, failures of a current request or errors in the separate write.
            if (error is CancellationException || error !is ObsoleteMetadata && current()) throw error
            null
        }
    }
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
        val title = MetadataSource(committed, onlyTarget, forTitle = true)
        val suggestions = MetadataSource(committed, onlyTarget, forTitle = false)
        sessions.launchWithSession(conversationId) { generateTitle(it, force = false, title) }
        sessions.launchWithSession(conversationId) { generateSuggestion(it, suggestions) }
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

    suspend fun generateTitle(conversationId: Uuid, force: Boolean = false) =
        sessions.withSession(conversationId) { generateTitle(it, force, null) }

    private suspend fun generateTitle(
        session: ConversationSession, force: Boolean, completed: MetadataSource?,
    ): Unit = withContext(ioDispatcher) {
        initialize(session)
        val incarnation = session.incarnation
        val source = completed ?: MetadataSource(session.committed.value, onlyTarget = null, forTitle = true)
        if (!force && source.conversation.title.isNotBlank()) return@withContext

        val request = host.titleRequest(force) ?: return@withContext
        try {
            val title = source.generate(session, incarnation, request, host::requestTitle) ?: return@withContext
            session.setTitle(title, incarnation, source) { host.persistTitle(session.id, it) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            error.printStackTrace()
            host.onTitleError(session.id, error)
        }
    }

    private suspend fun generateSuggestion(
        session: ConversationSession, source: MetadataSource,
    ): Unit = withContext(ioDispatcher) {
        try {
            val incarnation = session.incarnation
            val request = host.suggestionRequest() ?: return@withContext
            initialize(session)
            val suggestions = source.generate(session, incarnation, request, host::requestSuggestions) ?: return@withContext
            session.setSuggestions(suggestions, incarnation, source) { host.persistSuggestions(session.id, it) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            error.printStackTrace()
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
