package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationSummary
import me.rerere.rikkahub.data.model.InputOrigin
import kotlin.uuid.Uuid

data class LiveArchiveState(
    val busy: Boolean = false,
    val referencedArchiveIds: Set<String> = emptySet(),
)

interface ConversationDirectory {
    fun observeDirectory(): Flow<List<ConversationSummary>>
    suspend fun assignmentReceipts(calls: Set<Uuid>): List<InputOrigin.Assignment>
    suspend fun reportReceipts(orders: Set<InputOrigin.Assignment>): List<InputOrigin.Report>
    suspend fun diagnosticCandidates(observer: Uuid): List<Conversation>
    suspend fun updateTitle(id: Uuid, title: String)
    suspend fun updatePinStatus(id: Uuid, pinned: Boolean)
    suspend fun folderExists(folder: Uuid): Boolean
    suspend fun updateConversationFolderId(id: Uuid, folder: Uuid?): Boolean
    suspend fun setArchived(id: Uuid, archived: Boolean)
    suspend fun isArchived(id: Uuid): Boolean
    suspend fun updateConversationConfig(conversation: Conversation)
}

/** Operations that must see the same rows as the checkpoint store. */
interface ConversationRecords : ConversationStore, ConversationDirectory {
    suspend fun insertFork(source: Conversation, build: (Set<String>, (String) -> String) -> Conversation): Conversation
    suspend fun deleteRecord(conversationId: Uuid, previous: Conversation?, pendingUrls: Set<String>): Set<String>
    suspend fun afterDeletion(id: Uuid, candidates: Set<String>)
    suspend fun reconcilePendingReferenceCleanups(): Boolean
    fun cleanupUnreferencedAttachmentUrls(candidates: Set<String>)
    suspend fun releaseUnreferencedAttachmentUrl(url: String): Boolean
}
