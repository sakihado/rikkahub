package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.QueuedInput
import kotlin.uuid.Uuid

enum class ConversationWriteReason { USER_EDIT, CHECKPOINT, TERMINAL, RECOVERY }

/** Snapshot settings outside the session monitor; resolve missing values on its latest state. */
fun interface ConversationConfigurationSource {
    suspend fun snapshot(): (Conversation) -> Conversation
}

/** [previous] is the acknowledged baseline, null only for an insert. When present, remove the
 * exact [handoff] in the same transaction. Run [beforeCommit] after staging, just before SQL. */
class ConversationWrite(
    val previous: Conversation?,
    val current: Conversation,
    val reason: ConversationWriteReason,
    val removed: RemovedConversationReferences,
    val handoff: QueuedInput? = null,
    val beforeCommit: (suspend () -> Unit)? = null,
)

interface ConversationStore {
    /** Only absence returns null. An unreadable row must not become a fresh draft. */
    suspend fun read(id: Uuid): Conversation?
    suspend fun saveConfiguration(current: Conversation)
    suspend fun reconcileFolder(conversation: Conversation, existsInDatabase: Boolean): Uuid? =
        conversation.folderId

    /** Return the actual committed snapshot (folder membership can change). No derived maintenance. */
    suspend fun write(request: ConversationWrite): Conversation
    suspend fun readQueue(id: Uuid): List<QueuedInput> = emptyList()
    suspend fun changeQueue(id: Uuid, previous: QueuedInput?, next: QueuedInput?): Unit = error("No queue store")

    suspend fun hasPendingMaintenance(conversationId: Uuid): Boolean = false
    suspend fun afterWrite(current: Conversation, removed: RemovedConversationReferences): Boolean
}
