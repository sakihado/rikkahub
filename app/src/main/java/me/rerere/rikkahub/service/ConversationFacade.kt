package me.rerere.rikkahub.service

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import java.util.Locale
import kotlin.uuid.Uuid

class ChatError internal constructor(
    error: Throwable,
    val title: String? = null,
    val conversationId: Uuid? = null,
    val solution: ChatErrorSolution? = null,
    val failure: ExecutionFailure? = null,
) {
    val id = Uuid.random()
    val timestamp = System.currentTimeMillis()
    val facts = error.failureFacts()
    val terminal get() = failure as? TurnFailure
    // Local detail only. Do not retain the exception graph or forward this text to other clients.
    internal val detail = error.message
}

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

    fun addConversationReference(conversationId: Uuid)
    fun removeConversationReference(conversationId: Uuid)

    suspend fun initialize(conversationId: Uuid, assistantId: Uuid? = null, projectId: Uuid? = null)
    suspend fun initializeConversation(conversationId: Uuid, assistantId: Uuid? = null, projectId: Uuid? = null) =
        initialize(conversationId, assistantId, projectId)

    fun observeCommitted(conversationId: Uuid): StateFlow<Conversation>
    fun observePreview(conversationId: Uuid): StateFlow<TurnPreview?>
    fun observeDisplay(conversationId: Uuid): Flow<ConversationDisplay>
    /** Cold, reference-scoped observation of acknowledged revisions and disposable previews. */
    fun observeStream(conversationId: Uuid): Flow<ConversationStreamState>
    suspend fun getConversation(conversationId: Uuid): Conversation?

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

    /** A stale stop must not even pause the next execution’s inbox. Stop in perform is session-wide. */
    suspend fun stopExecution(conversationId: Uuid, executionId: Uuid)

    fun getInboxFlow(conversationId: Uuid): StateFlow<InboxState>
    fun observeExecution(conversationId: Uuid): Flow<RunningExecution?>
    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?>
    fun getReplyMessageIdFlow(conversationId: Uuid): StateFlow<Uuid?>
    fun getGenerationStartedAtFlow(conversationId: Uuid): StateFlow<Long?>
    fun observeRunningIds(): Flow<Set<Uuid>>

    suspend fun generateTitle(conversationId: Uuid, force: Boolean = false)
    fun translateMessage(conversationId: Uuid, message: UIMessage, targetLanguage: Locale)
    suspend fun clearTranslationField(conversationId: Uuid, messageId: Uuid)

    suspend fun updateWorkspaceCwd(conversationId: Uuid, workspaceCwd: String?)

    suspend fun toggleConversationPinned(conversationId: Uuid)
    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?)
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean
    suspend fun deleteFolder(folderId: Uuid)

    suspend fun deleteConversation(conversationId: Uuid)
    suspend fun releaseUploadedAttachmentUrl(url: String): Boolean = false
}
