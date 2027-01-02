package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.AuxiliaryRequest
import me.rerere.rikkahub.data.ai.translationRequest
import me.rerere.rikkahub.data.ai.resolve
import me.rerere.rikkahub.data.ai.ModelChoice
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ConversationMetaGenerator
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import android.app.Application
import java.util.Locale
import kotlin.uuid.Uuid

internal class ServicePostTurnHost(
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val metaGenerator: ConversationMetaGenerator,
    private val translationHandler: TranslationHandler,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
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
