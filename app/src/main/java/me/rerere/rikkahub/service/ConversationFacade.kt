package me.rerere.rikkahub.service

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import java.util.Locale
import kotlin.uuid.Uuid

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
    val resumeMessageId: Uuid? = null,
)

enum class ChatErrorSolution {
    CheckFastModelSettings,
}

/**
 * Unified conversation entry point shared across Android UI, Voice, Floating windows,
 * Foreground service, embedded Web routes/SSE, and coordinators.
 */
interface ConversationFacade {
    val errors: StateFlow<List<ChatError>>
    val generationDoneFlow: SharedFlow<Uuid>

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
        resumeMessageId: Uuid? = null,
    )

    fun dismissError(id: Uuid)
    fun clearAllErrors()

    fun addConversationReference(conversationId: Uuid)
    fun removeConversationReference(conversationId: Uuid)

    suspend fun initialize(conversationId: Uuid, assistantId: Uuid? = null)
    suspend fun initializeConversation(conversationId: Uuid, assistantId: Uuid? = null) =
        initialize(conversationId, assistantId)

    fun observeCommitted(conversationId: Uuid): StateFlow<Conversation>
    fun observePreview(conversationId: Uuid): StateFlow<TurnPreview?>
    fun observeDisplay(conversationId: Uuid): Flow<ConversationDisplay>
    /** Cold, reference-scoped observation of acknowledged revisions and disposable previews. */
    fun observeStream(conversationId: Uuid, selectAssistant: Boolean): Flow<ConversationStreamState>
    suspend fun getConversation(conversationId: Uuid): Conversation?

    fun isConversationStarted(conversationId: Uuid): Boolean
    fun isConversationPersisted(conversationId: Uuid): Boolean

    fun submit(id: Uuid, action: ConversationAction.Immediate, requestId: String? = null)
    suspend fun perform(id: Uuid, action: ConversationAction, requestId: String? = null): ActionResult

    fun enqueueVoiceMessage(conversationId: Uuid, text: String): Deferred<String?>
    fun postNotice(conversationId: Uuid, key: String, notice: UIMessagePart.Notice)
    fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage?
    fun finishEditQueuedMessage(conversationId: Uuid, messageId: Uuid, parts: List<UIMessagePart>? = null)

    /** Completes with true once a generic tool decision is saved, not when generation finishes. */
    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
    ): Deferred<Boolean>

    suspend fun stopGeneration(conversationId: Uuid)

    fun getInboxFlow(conversationId: Uuid): StateFlow<InboxState>
    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?>
    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?>
    fun getReplyMessageIdFlow(conversationId: Uuid): StateFlow<Uuid?>
    fun getGenerationStartedAtFlow(conversationId: Uuid): StateFlow<Long?>
    fun getConversationJobs(): Flow<Map<Uuid, Job?>>
    fun getActivityFlow(conversationId: Uuid): Flow<SessionActivity?>

    suspend fun generateTitle(conversationId: Uuid, force: Boolean = false)
    fun translateMessage(conversationId: Uuid, message: UIMessage, targetLanguage: Locale)
    suspend fun clearTranslationField(conversationId: Uuid, messageId: Uuid)

    suspend fun updateChatAssistant(conversationId: Uuid, update: (Assistant) -> Assistant)
    suspend fun updateWorkspaceCwd(conversationId: Uuid, workspaceCwd: String?)
    suspend fun updateWorkspaceHostAccess(conversationId: Uuid, enabled: Boolean)

    suspend fun toggleConversationPinned(conversationId: Uuid)
    suspend fun moveConversationToAssistant(conversationId: Uuid, assistantId: Uuid)
    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?)
    suspend fun updateDraftConversationFolder(conversationId: Uuid, folderId: Uuid?)
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean
    suspend fun deleteFolder(folderId: Uuid)

    suspend fun deleteConversation(conversationId: Uuid)
    suspend fun deleteConversationsOfAssistant(assistantId: Uuid)
    fun discardAssistantNewChatDraft(assistantId: Uuid)
    suspend fun setNodeFavorite(conversationId: Uuid, nodeId: Uuid, favorite: Boolean)
}
