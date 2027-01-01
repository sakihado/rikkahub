package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.AuxiliaryRequest
import me.rerere.rikkahub.data.ai.translationRequest
import me.rerere.rikkahub.data.ai.resolve
import me.rerere.rikkahub.data.ai.ModelChoice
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
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.withTranslation
import me.rerere.rikkahub.data.repository.ConversationRepository
import android.app.Application
import java.util.Locale
import kotlin.uuid.Uuid

internal interface PostTurnHost {
    suspend fun titleRequest(force: Boolean): AuxiliaryRequest?
    suspend fun suggestionRequest(): AuxiliaryRequest?
    suspend fun translationRequest(): AuxiliaryRequest
    fun launchWithSession(conversationId: Uuid, block: suspend (ConversationSession) -> Unit): Job
    suspend fun <T> withSession(conversationId: Uuid, block: suspend (ConversationSession) -> T): T
    suspend fun <T> withLoadedSession(conversationId: Uuid, block: suspend (ConversationSession) -> T): T
    suspend fun ensureInitialized(session: ConversationSession)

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
    private fun fastTarget() = settingsStore.settingsFlow.value.run { resolve(ModelChoice(fastModelId)) }

    override suspend fun titleRequest(force: Boolean) = settingsStore.awaitLoaded().run {
        if (!force && !enableAutoTitle) null else AuxiliaryRequest(
            resolve(ModelChoice(fastModelId)), titlePrompt, fastModelReasoningLevel, ::fastTarget,
        )
    }

    override suspend fun suggestionRequest() = settingsStore.awaitLoaded().run {
        if (!enableSuggestion) null else AuxiliaryRequest(
            resolve(ModelChoice(fastModelId)), suggestionPrompt, fastModelReasoningLevel, ::fastTarget,
        )
    }

    override suspend fun translationRequest() = settingsStore.awaitLoaded().translationRequest {
        settingsStore.settingsFlow.value.run { resolve(ModelChoice(translateModeId)) }
    }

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

    override suspend fun requestTitle(request: AuxiliaryRequest, conversation: Conversation): String =
        metaGenerator.generateTitle(request, conversation)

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

    override suspend fun requestSuggestions(request: AuxiliaryRequest, conversation: Conversation): List<String>? =
        metaGenerator.generateSuggestions(request, conversation)

    override suspend fun persistSuggestions(conversationId: Uuid, suggestions: List<String>) =
        conversationRepo.updateChatSuggestions(conversationId, suggestions)

    override fun translatingPlaceholder(): String = context.getString(R.string.translating)

    override fun streamTranslation(
        request: AuxiliaryRequest,
        sourceText: String,
        targetLanguage: Locale,
        onPartial: (String) -> Unit,
    ): Flow<*> = translationHandler.translateText(request, sourceText, targetLanguage, onPartial)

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
    fun onTurnCompleted(
        conversationId: Uuid, enableMemory: Boolean, committed: Conversation, onlyTarget: String?,
    ) {
        // A fast-model preference is not authorization to share collaboration material.
        // Bind both optional tasks to the completed branch and its actual main request key.
        val source = MetadataSource(committed, onlyTarget)
        host.launchWithSession(conversationId) { generateTitle(conversationId, force = false, source) }
        host.launchWithSession(conversationId) { generateSuggestion(conversationId, source) }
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
        host.withLoadedSession(conversationId) { session ->
            val incarnation = session.incarnation
            val conversation = session.committed.value
            if (!force && conversation.title.isNotBlank()) return@withLoadedSession

            val request = host.titleRequest(force) ?: return@withLoadedSession
            if (source != null && !source.allows(conversation, request)) return@withLoadedSession
            runCatching {
                val title = host.requestTitle(request, conversation)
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

    private suspend fun generateSuggestion(conversationId: Uuid, source: MetadataSource): Unit = withContext(ioDispatcher) {
        host.withSession(conversationId) { session ->
            runCatching {
                val request = host.suggestionRequest() ?: return@runCatching

                host.ensureInitialized(session)
                val incarnation = session.incarnation
                val conversation = session.committed.value
                if (!source.allows(conversation, request)) return@runCatching
                val suggestions = host.requestSuggestions(request, conversation)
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
