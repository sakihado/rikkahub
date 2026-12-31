package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.dataAccess
import me.rerere.rikkahub.data.ai.prefixKey
import android.app.Application
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.data.model.Project
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.recoverInterruptedTurn
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.hostshell.ShellApprovalStore
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.ConflictException
import me.rerere.rikkahub.web.NotFoundException
import java.io.File
import kotlin.uuid.Uuid

/**
 * Production [ConversationStore] and durable lifecycle coordinator (loading, interrupted-turn
 * recovery, FTS/reference cleanup reconciliation, forking, and deletion).
 */
internal class DatabaseConversationStore(
    private val context: Application,
    private val appScope: CoroutineScope,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val filesManager: FilesManager,
    private val chatDraftManager: ChatDraftManager,
    private val backgroundShellManager: BackgroundShellManager,
    private val shellApprovalStore: ShellApprovalStore?,
    private val sessionLookup: () -> ConversationSessionManager,
) : ConversationStore {
    private class InFlightForkPin(
        val sourceConversationId: Uuid,
        val attachmentUrls: Set<String>,
    )

    private val inFlightForkLock = Any()
    private val inFlightForks = LinkedHashSet<InFlightForkPin>()

    private val referenceCleanupStore = PendingReferenceCleanupStore(
        storageFile = PendingReferenceCleanupStore.defaultFile(context.noBackupFilesDir),
        json = JsonInstant,
    )

    private val referenceCleanupEnv = object : ReferenceCleanupEnvironment {
        override val uploadsDir: File
            get() = context.filesDir.resolve(FileFolders.UPLOAD)

        override suspend fun settingsReferencedUrls(): Set<String> =
            settingsStore.awaitLoaded().referencedLocalFileUrls()

        override suspend fun hasDatabaseFileReference(url: String): Boolean =
            conversationRepo.hasFileReference(url)

        override fun liveMemoryFileReferences(): Set<String> {
            val forkUrls = synchronized(inFlightForkLock) {
                inFlightForks.flatMapTo(LinkedHashSet()) { it.attachmentUrls }
            }
            val sessionUrls = sessionLookup().snapshot().flatMapTo(LinkedHashSet()) { session ->
                val pending = session.inbox.state.value.messages + listOfNotNull(session.submittingMessage)
                session.committed.value.attachmentUrls() + pending.flatMap { it.parts }.localFileUrls()
            }
            return sessionUrls + chatDraftManager.allReferencedLocalFileUrls() + forkUrls
        }

        override suspend fun deleteUploadedFile(file: File): Boolean =
            filesManager.deleteUploadedFile(file)

        override suspend fun conversationExistsInDatabase(conversationId: Uuid): Boolean =
            conversationRepo.existsConversationById(conversationId)

        override suspend fun hasDatabaseArchiveReference(conversationId: Uuid, archiveId: String): Boolean =
            conversationRepo.hasArchiveReference(conversationId, archiveId)

        override fun liveArchiveState(
            conversationId: Uuid,
            activeFlushConversationId: Uuid?,
        ): LiveArchiveState {
            val pinnedByFork = synchronized(inFlightForkLock) {
                inFlightForks.any { it.sourceConversationId == conversationId }
            }
            val session = sessionLookup().get(conversationId)
            val busy = pinnedByFork || (conversationId != activeFlushConversationId && session?.isGenerating == true)
            return LiveArchiveState(
                busy = busy,
                referencedArchiveIds = session?.committed?.value?.toolArchiveIds().orEmpty(),
            )
        }

        override suspend fun deleteArchives(conversationId: Uuid, archiveIds: Set<String>): Boolean =
            conversationRepo.deleteToolArchives(conversationId, archiveIds)

        override suspend fun listStoredArchiveIds(conversationId: Uuid): Set<String>? =
            conversationRepo.listToolArchiveIds(conversationId)

        override suspend fun hasCompleteReadableNodes(conversationId: Uuid): Boolean =
            conversationRepo.hasCompleteReadableNodes(conversationId)

        override suspend fun deleteConversationArchives(conversationId: Uuid): Boolean =
            conversationRepo.deleteConversationToolArchives(conversationId)
    }

    fun startStartupMaintenance() {
        chatDraftManager.setOrphanAttachmentHandler(::cleanupUnreferencedAttachmentUrls)
        appScope.launch(Dispatchers.IO) {
            try {
                chatDraftManager.migrateLegacy { id, preset ->
                    sessionLookup().withSession(id) { session ->
                        session.initialize(
                            load = { loadConversation(id) },
                            create = {
                                // A deleted preset remains an unresolved reference. Never adopt the current one.
                                Conversation.ofId(id, preset).bindConfig(settingsStore.awaitLoaded())
                            },
                        )
                        val chat = session.committed.value
                        if (chat.assistantId != preset || chat.messageNodes.isNotEmpty()) return@withSession false
                        session.retainDraft()
                        true
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ChatDraft", "Legacy draft not imported; original retained", e)
            }
        }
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

    fun cleanupQueuedAttachments(previous: QueuedMessage) {
        cleanupUnreferencedAttachmentUrls(previous.parts.localFileUrls())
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

    override suspend fun prepareWrite(): (Conversation) -> Conversation {
        val settings = settingsStore.awaitLoaded()
        return { it.bindConfig(settings) }
    }

    override suspend fun hasPendingMaintenance(conversationId: Uuid): Boolean =
        conversationRepo.hasPendingIndex(conversationId.toString()) ||
            referenceCleanupStore.hasPendingFor(conversationId)

    override suspend fun beforeWrite(
        conversationId: Uuid,
        removed: RemovedConversationReferences,
        reason: ConversationWriteReason,
    ): Any? = referenceCleanupStore.stageBeforeCommit(conversationId, removed)

    override suspend fun endWrite(stageToken: Any?) {
        referenceCleanupStore.releaseCommitStage(stageToken as? Long)
    }

    override suspend fun reconcileFolder(conversation: Conversation, existsInDatabase: Boolean): Uuid? =
        if (existsInDatabase) {
            conversationRepo.resolveLiveFolderId(conversation.id)
        } else {
            conversation.folderId?.takeIf { conversationRepo.folderExists(it) }
        }

    override suspend fun readQueue(id: Uuid) = conversationRepo.readQueue(id)

    override suspend fun changeQueue(id: Uuid, previous: QueuedInput?, next: QueuedInput?) =
        conversationRepo.changeQueue(id, previous, next)

    override suspend fun writeInput(previous: Conversation?, current: Conversation, input: QueuedInput) =
        conversationRepo.commitConversation(previous, current, handoff = input).conversation

    override suspend fun write(
        previous: Conversation?,
        current: Conversation,
        reason: ConversationWriteReason,
    ): Conversation =
        conversationRepo.commitConversation(previous, current, rewriteKnown = reason == ConversationWriteReason.RECOVERY).conversation

    override suspend fun afterWrite(
        previous: Conversation?,
        current: Conversation,
        reason: ConversationWriteReason,
    ): Boolean = afterWrite(previous, current, diffRemovedReferences(previous, current), reason)

    override suspend fun afterWrite(
        previous: Conversation?,
        current: Conversation,
        removed: RemovedConversationReferences,
        reason: ConversationWriteReason,
    ): Boolean {
        check(reason != ConversationWriteReason.CHECKPOINT)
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

    suspend fun newConversation(
        conversationId: Uuid,
        assistantId: Uuid? = null,
        project: Project? = null,
    ): Conversation = settingsStore.awaitLoaded().newConversation(conversationId, assistantId, project)

    suspend fun loadConversation(conversationId: Uuid): Conversation? {
        val conversation = conversationRepo.getConversationById(conversationId) ?: return null
        val bound = conversation.bindConfig(settingsStore.awaitLoaded())
        if (bound !== conversation) conversationRepo.updateConversationConfig(bound)
        val recovered = bound.recoverInterruptedTurn()
        val loaded = if (recovered !== bound) {
            val removed = diffRemovedReferences(bound, recovered)
            val token = runCatching { referenceCleanupStore.stageBeforeCommit(recovered.id, removed) }.getOrNull()
            try {
                write(bound, recovered, ConversationWriteReason.RECOVERY)
            } finally {
                referenceCleanupStore.releaseCommitStage(token)
            }
        } else {
            recovered
        }
        conversationRepo.reconcilePendingIndex(loaded.id.toString())
        if (referenceCleanupStore.hasPendingFor(loaded.id)) {
            reconcilePendingReferenceCleanups(scopeConversationId = loaded.id)
        }
        return loaded
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid,
        withLoadedSession: suspend (Uuid, suspend (ConversationSession) -> Conversation) -> Conversation,
        onForked: suspend (Conversation) -> Unit,
        expectedPrefix: String? = null,
    ): Conversation {
        var pin: InFlightForkPin? = null
        val copiedUploadUrls = LinkedHashSet<String>()
        var forkId: Uuid? = null
        try {
            val source = withLoadedSession(conversationId) { session ->
                val current = session.committed.value
                if (current.getMessageNodeByMessageId(messageId) == null) {
                    throw NotFoundException("Message not found")
                }
                if (expectedPrefix != null && current.prefixKey(messageId) != expectedPrefix) {
                    throw ConflictException("Branch selection changed before fork")
                }
                val forkPin = InFlightForkPin(current.id, current.attachmentUrls())
                synchronized(inFlightForkLock) { inFlightForks.add(forkPin) }
                pin = forkPin
                current
            }
            val existingTitles = conversationRepo.getTitlesOfAssistant(source.assistantId)
            val fork = source.fork(
                messageId,
                existingTitles,
                access = settingsStore.awaitLoaded().dataAccess(source),
                expectedPrefix = expectedPrefix,
                copyFile = { url ->
                    copyChatFile(url).also { copied ->
                        if (copied != url) copiedUploadUrls.add(copied)
                    }
                },
            ) ?: throw NotFoundException("Message not found")
            forkId = fork.id
            val forkConversation = prepareWrite()(fork)
            val persistedFork = conversationRepo.insertFork(source.id, forkConversation)
            onForked(persistedFork)
            return persistedFork
        } catch (e: Throwable) {
            if (copiedUploadUrls.isNotEmpty()) {
                withContext(NonCancellable) {
                    val persisted = forkId != null &&
                        runCatching { conversationRepo.existsConversationById(forkId) }.getOrDefault(true)
                    if (!persisted) cleanupUnreferencedAttachmentUrls(copiedUploadUrls)
                }
            }
            throw e
        } finally {
            pin?.let { synchronized(inFlightForkLock) { inFlightForks.remove(it) } }
        }
    }

    suspend fun deleteConversation(
        conversationId: Uuid,
        onRevokeDiagnostics: (Uuid) -> Unit,
    ) {
        onRevokeDiagnostics(conversationId)
        val discardedDraftUrls = chatDraftManager.discard(DraftKey.Conversation(conversationId))
        val sessionManager = sessionLookup()
        val session = sessionManager.getOrCreate(conversationId)
        session.inbox.pause()
        session.replace(newConversation(conversationId), existsInDatabase = false) { previous ->
            val stored = conversationRepo.getConversationById(conversationId)
            val candidateUrls = stored?.attachmentUrls().orEmpty() +
                previous?.attachmentUrls().orEmpty() +
                discardedDraftUrls +
                session.inbox.state.value.messages.flatMap { it.parts }.localFileUrls() +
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
        sessionManager.removeIfIdle(session)
        // [FORK-MERGE-POLICY: DRAFTS & HOST-SHELL] ChatDraftManager.discard above notifies active ChatVM via onDiscarded;
        // also clear conversation-scoped host shell approvals here.
        withContext(Dispatchers.IO) {
            try {
                reconcilePendingReferenceCleanups(scopeConversationId = conversationId)
            } catch (_: Exception) {
            }
        }
        shellApprovalStore?.clearConversation(conversationId.toString())
        appScope.launch { backgroundShellManager.killConversation(conversationId) }
    }

    private fun copyChatFile(url: String): String =
        filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()?.toString() ?: url
}
