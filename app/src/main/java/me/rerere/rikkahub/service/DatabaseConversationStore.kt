package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.rikkahub.data.files.AttachmentCopies
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import kotlin.uuid.Uuid

/** SQL and file adapter. The runtime supplies read-only facts, not a registry of sessions. */
internal class DatabaseConversationStore(
    private val context: Application,
    private val appScope: CoroutineScope,
    private val conversationRepo: ConversationRepository,
    private val copies: AttachmentCopies,
    private val settingsUrls: suspend () -> Set<String>,
    private val memoryUrls: () -> Set<String>,
    private val archiveState: (Uuid, Uuid?) -> LiveArchiveState,
    private val deleteUpload: suspend (File) -> Boolean,
    private val copyUpload: (String) -> String,
) : ConversationStore {
    private val referenceCleanupStore = PendingReferenceCleanupStore(
        storageFile = PendingReferenceCleanupStore.defaultFile(context.noBackupFilesDir),
        json = JsonInstant,
    )

    private val referenceCleanupEnv = object : ReferenceCleanupEnvironment {
        override val uploadsDir: File
            get() = context.filesDir.resolve(FileFolders.UPLOAD)

        override suspend fun settingsReferencedUrls(): Set<String> =
            settingsUrls()

        override suspend fun hasDatabaseFileReference(url: String): Boolean =
            conversationRepo.hasFileReference(url)

        override fun liveMemoryFileReferences(): Set<String> = memoryUrls()

        override suspend fun deleteUploadedFile(file: File): Boolean = copies.reclaim { deleteUpload(file) }

        override suspend fun conversationExistsInDatabase(conversationId: Uuid): Boolean =
            conversationRepo.existsConversationById(conversationId)

        override suspend fun hasDatabaseArchiveReference(conversationId: Uuid, archiveId: String): Boolean =
            conversationRepo.hasArchiveReference(conversationId, archiveId)

        override fun liveArchiveState(conversationId: Uuid, activeFlushConversationId: Uuid?) =
            archiveState(conversationId, activeFlushConversationId)

        override suspend fun deleteArchives(conversationId: Uuid, archiveIds: Set<String>): Boolean =
            copies.reclaim { conversationRepo.deleteToolArchives(conversationId, archiveIds) }

        override suspend fun listStoredArchiveIds(conversationId: Uuid): Set<String>? =
            conversationRepo.listToolArchiveIds(conversationId)

        override suspend fun hasCompleteReadableNodes(conversationId: Uuid): Boolean =
            conversationRepo.hasCompleteReadableNodes(conversationId)

        override suspend fun deleteConversationArchives(conversationId: Uuid): Boolean =
            copies.reclaim { conversationRepo.deleteConversationToolArchives(conversationId) }
    }

    fun startStartupMaintenance() {
        if (PendingReferenceCleanupStore.hasPendingFile(context.noBackupFilesDir)) {
            appScope.launch(Dispatchers.IO) {
                try {
                    reconcilePendingReferenceCleanups()
                } catch (_: Exception) {
                }
            }
        }
    }

    suspend fun reconcilePendingReferenceCleanups(
        scopeConversationId: Uuid? = null,
        activeFlushConversationId: Uuid? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        referenceCleanupStore.reconcile(
            env = referenceCleanupEnv,
            scopeConversationId = scopeConversationId,
            activeFlushConversationId = activeFlushConversationId,
        )
    }

    fun cleanupUnreferencedAttachmentUrls(candidates: Set<String>) {
        if (candidates.isEmpty()) return
        appScope.launch(Dispatchers.IO) { releaseAttachments(candidates) }
    }

    private suspend fun releaseAttachments(candidates: Set<String>) {
        try {
            referenceCleanupStore.recordAttachments(candidates)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return // An unrecorded orphan is safer than guessing ownership.
        }
        reconcilePendingReferenceCleanups()
    }

    suspend fun releaseUnreferencedAttachmentUrl(url: String): Boolean = withContext(Dispatchers.IO) {
        val file = resolveManagedUploadFile(referenceCleanupEnv.uploadsDir, url) ?: return@withContext false
        releaseAttachments(setOf(url))
        !file.exists()
    }

    override suspend fun read(id: Uuid) = conversationRepo.getConversationById(id)

    override suspend fun saveConfiguration(current: Conversation) = conversationRepo.updateConversationConfig(current)

    override suspend fun hasPendingMaintenance(conversationId: Uuid): Boolean =
        conversationRepo.hasPendingIndex(conversationId.toString()) ||
            referenceCleanupStore.hasPendingFor(conversationId)

    override suspend fun reconcileFolder(conversation: Conversation, existsInDatabase: Boolean): Uuid? =
        if (existsInDatabase) {
            conversationRepo.resolveLiveFolderId(conversation.id)
        } else {
            conversation.folderId?.takeIf { conversationRepo.folderExists(it) }
        }

    override suspend fun readQueue(id: Uuid) = conversationRepo.readQueue(id)

    override suspend fun changeQueue(id: Uuid, previous: QueuedInput?, next: QueuedInput?) =
        conversationRepo.changeQueue(id, previous, next)

    override suspend fun write(request: ConversationWrite): Conversation {
        val token = if (request.removed.isEmpty) null else runCatching {
            referenceCleanupStore.stageBeforeCommit(request.current.id, request.removed)
        }.getOrNull()
        try {
            request.beforeCommit?.invoke()
            return conversationRepo.commitConversation(
                request.previous, request.current,
                rewriteKnown = request.reason == ConversationWriteReason.RECOVERY,
                handoff = request.handoff,
            ).conversation
        } finally {
            runCatching { referenceCleanupStore.releaseCommitStage(token) }
        }
    }

    override suspend fun afterWrite(current: Conversation, removed: RemovedConversationReferences): Boolean {
        return withContext(Dispatchers.IO) {
            maintainCommittedConversation(
                current = current,
                removed = removed,
                reconcileIndex = conversationRepo::reconcilePendingIndex,
                reconcileReferences = { candidates ->
                    referenceCleanupStore.ensureRecorded(current.id, candidates)
                    reconcilePendingReferenceCleanups(
                        scopeConversationId = current.id,
                        activeFlushConversationId = current.id,
                    )
                },
            )
        }
    }

    suspend fun insertFork(source: Conversation, build: (Set<String>, (String) -> String) -> Conversation): Conversation {
        val copiedUploadUrls = LinkedHashSet<String>()
        var forkId: Uuid? = null
        try {
            val existingTitles = conversationRepo.getTitlesOfAssistant(source.assistantId)
            val fork = build(existingTitles) { url ->
                copyUpload(url).also { copied -> if (copied != url) copiedUploadUrls.add(copied) }
            }
            forkId = fork.id
            return conversationRepo.insertFork(source.id, fork)
        } catch (e: Throwable) {
            if (copiedUploadUrls.isNotEmpty()) {
                withContext(NonCancellable) {
                    val persisted = forkId != null &&
                        runCatching { conversationRepo.existsConversationById(forkId) }.getOrDefault(true)
                    if (!persisted) cleanupUnreferencedAttachmentUrls(copiedUploadUrls)
                }
            }
            throw e
        }
    }

    suspend fun deleteRecord(conversationId: Uuid, previous: Conversation?, pendingUrls: Set<String>) {
        val stored = conversationRepo.getConversationById(conversationId)
        val candidateUrls = stored?.attachmentUrls().orEmpty() +
            previous?.attachmentUrls().orEmpty() +
            pendingUrls +
            conversationRepo.readQueue(conversationId).flatMap { it.parts }.localFileUrls()
        val candidateArchives = stored?.toolArchiveIds().orEmpty() +
            previous?.toolArchiveIds().orEmpty()
        val token = runCatching {
            referenceCleanupStore.stageConversationDeletion(conversationId, candidateUrls, candidateArchives)
        }.getOrNull()
        try {
            if (stored != null) conversationRepo.deleteConversationRecord(stored)
        } finally {
            referenceCleanupStore.releaseCommitStage(token)
        }
    }
}
