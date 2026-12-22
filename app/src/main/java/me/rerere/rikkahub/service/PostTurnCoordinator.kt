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
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ConversationMetaGenerator
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.withTranslation
import me.rerere.rikkahub.data.repository.ConversationRepository
import android.app.Application
import java.util.Locale
import kotlin.uuid.Uuid

internal interface PostTurnHost {
    suspend fun awaitSettings(): Settings
    fun launchWithSession(conversationId: Uuid, block: suspend (ConversationSession) -> Unit): Job
    suspend fun <T> withSession(conversationId: Uuid, block: suspend (ConversationSession) -> T): T
    suspend fun <T> withLoadedSession(conversationId: Uuid, block: suspend (ConversationSession) -> T): T
    suspend fun ensureInitialized(session: ConversationSession)

    suspend fun requestTitle(settings: Settings, conversation: Conversation): String
    suspend fun persistTitle(conversationId: Uuid, title: String)
    fun onTitleError(conversationId: Uuid, error: Throwable)

    suspend fun requestSuggestions(settings: Settings, conversation: Conversation): List<String>?
    suspend fun persistSuggestions(conversationId: Uuid, suggestions: List<String>)

    fun translatingPlaceholder(): String
    fun streamTranslation(
        settings: Settings,
        sourceText: String,
        targetLanguage: Locale,
        onPartial: (String) -> Unit,
    ): Flow<*>
    fun onTranslationError(conversationId: Uuid, error: Throwable)

    fun scheduleMemoryOnTurnFinished(conversation: Conversation)
    fun notifyMemoryConversationLeft(conversationId: Uuid)
    suspend fun notifyMemoryConversationForked(conversation: Conversation)
}

internal class ServicePostTurnHost(
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val metaGenerator: ConversationMetaGenerator,
    private val translationHandler: TranslationHandler,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
    private val sessionManager: ConversationSessionManager,
    private val ensureSessionInitialized: suspend (ConversationSession) -> Unit,
    private val onLoadedSession: suspend (Uuid, suspend (ConversationSession) -> Unit) -> Unit,
    private val addError: (Throwable, Uuid?, String?, ChatErrorSolution?) -> Unit,
) : PostTurnHost {
    override suspend fun awaitSettings(): Settings = settingsStore.awaitLoaded()

    override fun launchWithSession(
        conversationId: Uuid,
        block: suspend (ConversationSession) -> Unit,
    ): Job = sessionManager.launchWithSession(conversationId, block)

    override suspend fun <T> withSession(
        conversationId: Uuid,
        block: suspend (ConversationSession) -> T,
    ): T = sessionManager.withSession(conversationId, block)

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T> withLoadedSession(
        conversationId: Uuid,
        block: suspend (ConversationSession) -> T,
    ): T {
        var result: Any? = null
        onLoadedSession(conversationId) { session -> result = block(session) }
        return result as T
    }

    override suspend fun ensureInitialized(session: ConversationSession) =
        ensureSessionInitialized(session)

    override suspend fun requestTitle(settings: Settings, conversation: Conversation): String =
        metaGenerator.generateTitle(settings, conversation)

    override suspend fun persistTitle(conversationId: Uuid, title: String) =
        conversationRepo.updateTitle(conversationId, title)

    override fun onTitleError(conversationId: Uuid, error: Throwable) {
        addError(
            error,
            conversationId,
            context.getString(R.string.error_title_generate_title),
            ChatErrorSolution.CheckFastModelSettings,
        )
    }

    override suspend fun requestSuggestions(settings: Settings, conversation: Conversation): List<String>? =
        metaGenerator.generateSuggestions(settings, conversation)

    override suspend fun persistSuggestions(conversationId: Uuid, suggestions: List<String>) =
        conversationRepo.updateChatSuggestions(conversationId, suggestions)

    override fun translatingPlaceholder(): String = context.getString(R.string.translating)

    override fun streamTranslation(
        settings: Settings,
        sourceText: String,
        targetLanguage: Locale,
        onPartial: (String) -> Unit,
    ): Flow<*> = translationHandler.translateText(settings, sourceText, targetLanguage, onPartial)

    override fun onTranslationError(conversationId: Uuid, error: Throwable) {
        addError(error, conversationId, context.getString(R.string.error_title_translate_message), null)
    }

    override fun scheduleMemoryOnTurnFinished(conversation: Conversation) =
        memoryConsolidationScheduler.onTurnFinished(conversation)

    override fun notifyMemoryConversationLeft(conversationId: Uuid) =
        memoryConsolidationScheduler.onConversationLeft(conversationId)

    override suspend fun notifyMemoryConversationForked(conversation: Conversation) =
        memoryConsolidationScheduler.onConversationForked(conversation)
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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    fun onTurnCompleted(conversationId: Uuid, enableMemory: Boolean, committed: Conversation) {
        host.launchWithSession(conversationId) { generateTitle(conversationId, force = false) }
        host.launchWithSession(conversationId) { generateSuggestion(conversationId) }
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

    suspend fun generateTitle(
        conversationId: Uuid,
        force: Boolean = false,
    ): Unit = withContext(ioDispatcher) {
        host.withLoadedSession(conversationId) { session ->
            val incarnation = session.incarnation
            val conversation = session.committed.value
            if (!force && conversation.title.isNotBlank()) return@withLoadedSession

            val settings = host.awaitSettings()
            // Automatic generation only runs when enabled; manual regeneration always runs.
            if (!force && !settings.enableAutoTitle) return@withLoadedSession

            runCatching {
                val title = host.requestTitle(settings, conversation)
                session.updateMetadata(
                    transform = { it.copy(title = title) },
                    persist = { host.persistTitle(conversationId, title) },
                    expectedIncarnation = incarnation,
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                error.printStackTrace()
                host.onTitleError(conversationId, error)
            }
        }
    }

    suspend fun generateSuggestion(conversationId: Uuid): Unit = withContext(ioDispatcher) {
        host.withSession(conversationId) { session ->
            runCatching {
                val settings = host.awaitSettings()
                if (!settings.enableSuggestion) return@runCatching

                host.ensureInitialized(session)
                val incarnation = session.incarnation
                val suggestions = host.requestSuggestions(settings, session.committed.value)
                    ?: return@runCatching

                session.updateMetadata(
                    transform = { it.copy(chatSuggestions = suggestions) },
                    persist = { host.persistSuggestions(conversationId, suggestions) },
                    expectedIncarnation = incarnation,
                )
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
        host.withSession(conversationId) { session ->
            try {
                host.ensureInitialized(session)
                val settings = host.awaitSettings()
                val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()
                if (messageText.isBlank()) return@withSession

                val loadingText = host.translatingPlaceholder()
                session.update { it.withTranslation(message.id, loadingText) }

                host.streamTranslation(
                    settings = settings,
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
