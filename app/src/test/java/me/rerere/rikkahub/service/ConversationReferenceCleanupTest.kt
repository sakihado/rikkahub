package me.rerere.rikkahub.service

import android.content.Context
import me.rerere.rikkahub.data.files.AttachmentCopies
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.repository.HistoryDatabase
import org.mockito.Mockito
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.ToolOutputArchive
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.deleteMessage
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.addCandidate
import me.rerere.ai.provider.executionSource
import me.rerere.rikkahub.data.ai.startOriginalTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.uuid.Uuid

class ConversationReferenceCleanupTest {
    @Test fun `backup keeps files between snapshot and last copy and releases even on failure`() = runTest {
        val copies = me.rerere.rikkahub.data.files.AttachmentCopies()
        var deleted = false
        suspend fun cleanup() = copies.reclaim { deleted = true; true }
        val failure = runCatching {
            copies.copying {
                assertFalse(cleanup())
                assertFalse(deleted)
                error("copy failed")
            }
        }
        assertEquals("copy failed", failure.exceptionOrNull()?.message)
        assertTrue(cleanup())
        assertTrue(deleted)
    }

    @get:Rule
    val temporary = TemporaryFolder()

    private class Harness(root: File) {
        val uploadsDir = File(root, "files/upload").apply { mkdirs() }
        val archivesDir = File(root, "files/conversation_tool_archives").apply { mkdirs() }
        val noBackupDir = File(root, "no_backup").apply { mkdirs() }
        val toolOutputStore = ToolOutputStore.inDirectory(archivesDir)

        val storedConversations = linkedMapOf<Uuid, Conversation>()
        val extraRawNodeBlobs = linkedMapOf<Uuid, MutableList<String>>()
        val unreadableNodeConversations = mutableSetOf<Uuid>()
        val liveSessions = linkedMapOf<Uuid, ConversationSession>()
        val draftUrls = linkedSetOf<String>()
        val pinnedForkConversations = mutableSetOf<Uuid>()
        val pinnedForkUrls = linkedSetOf<String>()
        var settings: Settings = Settings()

        var failSettingsRead = false
        var failFileDbLookup = false
        var failArchiveDbLookup = false
        var failConversationExistsLookup = false
        val undeletableFiles = mutableSetOf<File>()
        val undeletableArchives = mutableSetOf<Pair<Uuid, String>>()
        val undeletableArchiveDirs = mutableSetOf<Uuid>()
        val pendingIndexes = mutableSetOf<String>()
        var indexAttempts = 0
        var cleanupRuns = 0

        fun newCleanupStore() = PendingReferenceCleanupStore(
            PendingReferenceCleanupStore.defaultFile(noBackupDir)
        )

        fun createUploadFile(name: String, content: String = name): Pair<File, String> {
            val file = File(uploadsDir, name).apply { writeText(content) }
            return file to "file://${file.absolutePath}"
        }

        fun archiveFile(conversationId: Uuid, archiveId: String): File =
            File(File(archivesDir, conversationId.toString()), "$archiveId.txt")

        fun environment(): ReferenceCleanupEnvironment = object : ReferenceCleanupEnvironment {
            override val uploadsDir: File = this@Harness.uploadsDir

            override suspend fun settingsReferencedUrls(): Set<String> {
                if (failSettingsRead) throw IOException("settings unreadable")
                return settings.referencedLocalFileUrls()
            }

            override suspend fun databaseFileReferences(urls: Set<String>) = urls.filterTo(mutableSetOf()) { url ->
                if (failFileDbLookup) throw IOException("sqlite file lookup failed")
                val encoded = "\"$url\""
                storedConversations.values.any { url in it.attachmentUrls() } ||
                    extraRawNodeBlobs.values.flatten().any { it.contains(encoded) }
            }

            override fun liveMemoryFileReferences(): Set<String> = buildSet {
                addAll(draftUrls)
                addAll(pinnedForkUrls)
                for (session in liveSessions.values) {
                    addAll(session.committed.value.attachmentUrls())
                    for (queued in session.inbox.state.value.messages) {
                        for (part in queued.parts) {
                            if (part is UIMessagePart.Image && part.url.startsWith("file://")) add(part.url)
                            if (part is UIMessagePart.Document && part.url.startsWith("file://")) add(part.url)
                        }
                    }
                    session.submittingMessage?.parts?.forEach { part ->
                        if (part is UIMessagePart.Image && part.url.startsWith("file://")) add(part.url)
                        if (part is UIMessagePart.Document && part.url.startsWith("file://")) add(part.url)
                    }
                }
            }

            override suspend fun deleteUploadedFile(file: File): Boolean {
                if (file in undeletableFiles) return false
                return !file.exists() || (file.delete() && !file.exists())
            }

            override suspend fun conversationExistsInDatabase(conversationId: Uuid): Boolean {
                if (failConversationExistsLookup) throw IOException("sqlite exists lookup failed")
                return conversationId in storedConversations
            }

            override suspend fun hasDatabaseArchiveReference(conversationId: Uuid, archiveId: String): Boolean {
                if (failArchiveDbLookup) throw IOException("sqlite archive lookup failed")
                val encoded = "\"$archiveId\""
                val inDecoded = storedConversations[conversationId]?.toolArchiveIds()?.contains(archiveId) == true
                val inRaw = extraRawNodeBlobs[conversationId].orEmpty().any { it.contains(encoded) }
                return inDecoded || inRaw
            }

            override fun liveArchiveState(
                conversationId: Uuid,
                activeFlushConversationId: Uuid?,
            ): LiveArchiveState {
                val session = liveSessions[conversationId]
                val busy = conversationId in pinnedForkConversations ||
                    (conversationId != activeFlushConversationId && session?.isGenerating == true)
                return LiveArchiveState(
                    busy = busy,
                    referencedArchiveIds = session?.committed?.value?.toolArchiveIds().orEmpty(),
                )
            }

            override suspend fun deleteArchives(conversationId: Uuid, archiveIds: Set<String>): Boolean {
                val blocked = archiveIds.filter { (conversationId to it) in undeletableArchives }.toSet()
                val allowed = archiveIds - blocked
                val deletedAllowed = toolOutputStore.deleteArchives(conversationId, allowed)
                return blocked.isEmpty() && deletedAllowed
            }

            override suspend fun listStoredArchiveIds(conversationId: Uuid): Set<String>? =
                toolOutputStore.listArchiveIds(conversationId)

            override suspend fun hasCompleteReadableNodes(conversationId: Uuid): Boolean =
                conversationId !in unreadableNodeConversations

            override suspend fun deleteConversationArchives(conversationId: Uuid): Boolean {
                if (conversationId in undeletableArchiveDirs) return false
                return toolOutputStore.deleteConversation(conversationId)
            }
        }

        fun createStore(
            cleanupStore: PendingReferenceCleanupStore,
            failMainWrite: () -> Throwable? = { null },
            crashAfterMainCommit: () -> Boolean = { false },
        ): ConversationStore = object : ConversationStore {
            override suspend fun read(id: Uuid) = storedConversations[id]
            override suspend fun saveConfiguration(current: Conversation) { storedConversations[current.id] = current }

            override suspend fun hasPendingMaintenance(conversationId: Uuid): Boolean =
                conversationId.toString() in pendingIndexes || cleanupStore.hasPendingFor(conversationId)

            override suspend fun write(request: ConversationWrite): Conversation {
                val current = request.current
                val token = cleanupStore.stageBeforeCommit(current.id, request.removed)
                try {
                    request.beforeCommit?.invoke()
                    failMainWrite()?.let { throw it }
                    storedConversations[current.id] = current
                    if (request.previous?.messageNodes != current.messageNodes) pendingIndexes += current.id.toString()
                    if (crashAfterMainCommit()) throw SimulatedProcessCrash()
                    return current
                } finally {
                    cleanupStore.releaseCommitStage(token)
                }
            }

            override suspend fun afterWrite(current: Conversation, removed: RemovedConversationReferences): Boolean {
                indexAttempts++
                pendingIndexes -= current.id.toString()
                cleanupRuns++
                return maintainCommittedConversation(
                    current = current,
                    removed = removed,
                    reconcileIndex = { true },
                    reconcileReferences = { candidates ->
                        cleanupStore.ensureRecorded(current.id, candidates)
                        cleanupStore.reconcile(
                            env = environment(),
                            scopeConversationId = current.id,
                            activeFlushConversationId = current.id,
                            uploads = candidates.attachmentUrls,
                        )
                    },
                )
            }
        }
    }

    private class SimulatedProcessCrash : RuntimeException("simulated process death after SQLite commit")

    private fun archivedToolMessage(
        callId: String,
        archive: ToolOutputArchive,
        attachmentUrl: String? = null,
    ): UIMessage {
        val output = buildList {
            add(UIMessagePart.Text("truncated preview", metadata = archive.metadata))
            if (attachmentUrl != null) add(UIMessagePart.Image(attachmentUrl))
        }
        return UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = callId,
                    toolName = "workspace_shell",
                    input = "{}",
                    output = output,
                )
            ),
            committedPartCount = 1,
            stepCount = 1,
            stopReason = AssistantStopReason.RUNNING,
        )
    }

    @Test
    fun `intermediate checkpoint attachments and archives on a new chat stay untouched mid-turn and clean up at terminal`() = runTest {
        val harness = Harness(temporary.root)
        val cleanupStore = harness.newCleanupStore()
        val id = Uuid.random()
        val (midFile, midUrl) = harness.createUploadFile("mid-step.png")
        val (finalFile, finalUrl) = harness.createUploadFile("final-step.png")
        val midArchive = harness.toolOutputStore.write(id, "intermediate output".repeat(40))
        val finalArchive = harness.toolOutputStore.write(id, "final output".repeat(40))

        val session = ConversationSession(id, Conversation.ofId(id), this, harness.createStore(cleanupStore), {})
        harness.liveSessions[id] = session
        session.initialize(load = { null }, create = { Conversation.ofId(id, newConversation = true) })

        val replyNodeId = Uuid.random()
        val step1 = archivedToolMessage("call_1", midArchive, midUrl)
        session.update { it.upsertMessage(replyNodeId, step1) }
        session.checkpoint(replyNodeId, step1)
        // Append-only checkpoint must not write a pending cleanup journal.
        assertFalse(PendingReferenceCleanupStore.hasPendingFile(harness.noBackupDir))

        // Step 2 replaces step1's attachment & archive before terminal flush.
        val step2 = step1.copy(
            parts = archivedToolMessage("call_2", finalArchive, finalUrl).parts,
            stepCount = 2,
        )
        session.update { it.upsertMessage(replyNodeId, step2) }
        session.checkpoint(replyNodeId, step2)

        // Checkpoints MUST NOT run derived FTS or attachment/archive GC mid-turn, but DO persist candidates.
        assertEquals(0, harness.cleanupRuns)
        assertTrue(PendingReferenceCleanupStore.hasPendingFile(harness.noBackupDir))
        assertTrue(midFile.exists())
        assertTrue(harness.archiveFile(id, midArchive.archiveId).exists())

        // Terminal save reconciles FTS once and deletes the intermediate orphans while keeping final refs.
        session.update {
            it.upsertMessage(replyNodeId, step2.copy(stopReason = AssistantStopReason.COMPLETED))
        }
        session.finishGeneration()

        assertEquals(1, harness.cleanupRuns)
        assertFalse("Intermediate attachment from checkpoint 1 must be cleaned", midFile.exists())
        assertFalse(
            "Intermediate tool archive from checkpoint 1 must be cleaned",
            harness.archiveFile(id, midArchive.archiveId).exists(),
        )
        assertTrue(finalFile.exists())
        assertTrue(harness.archiveFile(id, finalArchive.archiveId).exists())
        assertFalse(PendingReferenceCleanupStore.hasPendingFile(harness.noBackupDir))
    }

    @Test
    fun `deleting one branch on the same node removes only its unshared archive without touching unselected branch or fork`() = runTest {
        val harness = Harness(temporary.root)
        val cleanupStore = harness.newCleanupStore()
        val sourceId = Uuid.random()
        val forkId = Uuid.random()

        val deletedOnly = harness.toolOutputStore.write(sourceId, "deleted branch only")
        val sharedAcrossBranches = harness.toolOutputStore.write(sourceId, "shared with unselected branch")
        harness.toolOutputStore.copyReferenced(
            sourceId,
            forkId,
            setOf(deletedOnly.archiveId, sharedAcrossBranches.archiveId),
        )

        val branchKeep = archivedToolMessage("keep", sharedAcrossBranches)
            .copy(stopReason = AssistantStopReason.COMPLETED)
        val branchRemove = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = archivedToolMessage("rm1", deletedOnly).parts +
                archivedToolMessage("rm2", sharedAcrossBranches).parts,
            stopReason = AssistantStopReason.COMPLETED,
        )
        val node = MessageNode(messages = listOf(branchKeep, branchRemove), selectIndex = 1)
        val initial = Conversation.ofId(sourceId, messages = listOf(node))
        harness.storedConversations[sourceId] = initial
        harness.storedConversations[forkId] = Conversation.ofId(
            forkId,
            messages = listOf(MessageNode(messages = listOf(branchKeep, branchRemove), selectIndex = 1)),
        )

        val session = ConversationSession(sourceId, Conversation.ofId(sourceId), this, harness.createStore(cleanupStore), {})
        harness.liveSessions[sourceId] = session
        session.initialize(load = { harness.storedConversations[sourceId] })

        session.update { checkNotNull(it.deleteMessage(branchRemove.id)) }
        session.flush()

        assertFalse(
            "Archive exclusive to deleted branch on the same node must be deleted",
            harness.archiveFile(sourceId, deletedOnly.archiveId).exists(),
        )
        assertTrue(
            "Archive still referenced by remaining branch on same node must be retained",
            harness.archiveFile(sourceId, sharedAcrossBranches.archiveId).exists(),
        )
        assertTrue(
            "Fork's independent copy of the deleted archive must remain intact",
            harness.archiveFile(forkId, deletedOnly.archiveId).exists(),
        )
    }

    @Test
    fun `crash after completed commit recovers orphan attachment and archive across process restart without pending index`() = runTest {
        val harness = Harness(temporary.root)
        val firstProcessStore = harness.newCleanupStore()
        val id = Uuid.random()
        val (orphanFile, orphanUrl) = harness.createUploadFile("crash-orphan.png")
        val orphanArchive = harness.toolOutputStore.write(id, "orphan archive across restart")

        val withRefs = archivedToolMessage("call_1", orphanArchive, orphanUrl)
            .copy(stopReason = AssistantStopReason.COMPLETED)
        val initial = Conversation.ofId(id, messages = listOf(MessageNode.of(withRefs)))
        harness.storedConversations[id] = initial

        var crashNow = false
        val session1 = ConversationSession(
            id,
            Conversation.ofId(id),
            this,
            harness.createStore(firstProcessStore, crashAfterMainCommit = { crashNow }),
            {},
        )
        harness.liveSessions[id] = session1
        session1.initialize(load = { harness.storedConversations[id] })

        val cleanDone = UIMessage.assistant("completed without refs").copy(stopReason = AssistantStopReason.COMPLETED)
        session1.update { it.copy(messageNodes = listOf(MessageNode.of(cleanDone))) }
        crashNow = true
        assertTrue(runCatching { session1.flush() }.exceptionOrNull() is SimulatedProcessCrash)

        // Simulate FTS already clean (no pending index marker!) and tail message already COMPLETED in a fresh process.
        harness.pendingIndexes.clear()
        harness.liveSessions.clear()
        assertTrue(orphanFile.exists())
        assertTrue(harness.archiveFile(id, orphanArchive.archiveId).exists())
        assertTrue(
            "Durable cleanup journal must survive process death independently of message_fts_pending",
            PendingReferenceCleanupStore.hasPendingFile(harness.noBackupDir),
        )

        val secondProcessStore = harness.newCleanupStore()
        // Also verify a reopened ConversationSession arms pendingMaintenance on initialize and drains cleanly on flush.
        val reopenedSession = ConversationSession(
            id,
            Conversation.ofId(id),
            this,
            harness.createStore(secondProcessStore),
            {},
        )
        harness.liveSessions[id] = reopenedSession
        reopenedSession.initialize(load = { harness.storedConversations[id] })
        reopenedSession.flush()
        // Startup, not an arbitrary conversation open, owns old global upload records.
        assertTrue(orphanFile.exists())
        assertFalse(harness.archiveFile(id, orphanArchive.archiveId).exists())
        assertTrue(secondProcessStore.reconcile(harness.environment()))
        assertFalse(orphanFile.exists())
        assertFalse(harness.archiveFile(id, orphanArchive.archiveId).exists())
        assertFalse(PendingReferenceCleanupStore.hasPendingFile(harness.noBackupDir))
    }

    @Test
    fun `uncertain ownership live references settings avatars and deletion failures strictly retain files until safe`() = runTest {
        val harness = Harness(temporary.root)
        val cleanupStore = harness.newCleanupStore()
        val id = Uuid.random()

        val (avatarFile, avatarUrl) = harness.createUploadFile("avatar.png")
        val (draftFile, draftUrl) = harness.createUploadFile("draft.png")
        val (lockedFile, lockedUrl) = harness.createUploadFile("locked.png")
        val externalFile = File(temporary.root, "outside.png").apply { writeText("outside") }
        val externalUrl = "file://${externalFile.absolutePath}"
        val skippedRowArchive = harness.toolOutputStore.write(id, "held by malformed skipped sqlite row")
        val forkPinnedArchive = harness.toolOutputStore.write(id, "pinned by concurrent fork")

        harness.settings = Settings(
            assistants = listOf(Assistant(avatar = Avatar.Image(avatarUrl))),
        )
        harness.draftUrls += draftUrl
        harness.undeletableFiles += lockedFile
        harness.extraRawNodeBlobs.getOrPut(id) { mutableListOf() } +=
            """{"broken_json_still_referencing":"${skippedRowArchive.archiveId}"}"""
        harness.pinnedForkConversations += id

        val token = cleanupStore.stageBeforeCommit(
            id,
            RemovedConversationReferences(
                attachmentUrls = setOf(avatarUrl, draftUrl, lockedUrl, externalUrl),
                archiveIds = setOf(skippedRowArchive.archiveId, forkPinnedArchive.archiveId),
            ),
        )
        cleanupStore.releaseCommitStage(token)

        // 1. SQLite or Settings lookup errors must fail closed and retain every file.
        harness.failSettingsRead = true
        harness.failArchiveDbLookup = true
        assertFalse(cleanupStore.reconcile(harness.environment()))
        harness.failSettingsRead = false
        harness.failFileDbLookup = true
        assertFalse(cleanupStore.reconcile(harness.environment()))
        assertTrue(avatarFile.exists() && draftFile.exists() && lockedFile.exists() && externalFile.exists())
        assertTrue(harness.archiveFile(id, skippedRowArchive.archiveId).exists())
        assertTrue(harness.archiveFile(id, forkPinnedArchive.archiveId).exists())

        // 2. DB recovers, but avatar (Settings), draft (live memory), locked file (delete fails),
        //    skipped malformed row, and in-flight fork pin must ALL retain their files.
        harness.failFileDbLookup = false
        harness.failArchiveDbLookup = false
        assertFalse(cleanupStore.reconcile(harness.environment()))
        assertTrue("Settings avatar in upload/ must be preserved", avatarFile.exists())
        assertTrue("Live draft attachment must be preserved", draftFile.exists())
        assertTrue("Failed disk delete must stay pending", lockedFile.exists())
        assertTrue("External file outside upload/ must never be deleted", externalFile.exists())
        assertTrue(
            "Archive still appearing in a skipped malformed DB row must be retained",
            harness.archiveFile(id, skippedRowArchive.archiveId).exists(),
        )
        assertTrue(
            "Archive pinned by an in-flight fork must be retained",
            harness.archiveFile(id, forkPinnedArchive.archiveId).exists(),
        )

        // 3. Once draft releases, fork finishes, and disk unlock succeeds, only provable orphans are deleted.
        harness.draftUrls.clear()
        harness.undeletableFiles.clear()
        harness.pinnedForkConversations.clear()

        // Reopen store in a simulated restart to prove deferred items remained durably queued.
        val reopened = harness.newCleanupStore()
        assertTrue(reopened.reconcile(harness.environment()))
        assertTrue(avatarFile.exists())
        assertTrue(externalFile.exists())
        assertTrue(harness.archiveFile(id, skippedRowArchive.archiveId).exists())
        assertFalse(draftFile.exists())
        assertFalse(lockedFile.exists())
        assertFalse(harness.archiveFile(id, forkPinnedArchive.archiveId).exists())
        assertFalse(PendingReferenceCleanupStore.hasPendingFile(harness.noBackupDir))
    }

    @Test
    fun `in-memory intermediate drops and re-added references across multiple steps clean only true orphans`() = runTest {
        val harness = Harness(temporary.root)
        val cleanupStore = harness.newCleanupStore()
        val id = Uuid.random()
        val (memDroppedFile, memDroppedUrl) = harness.createUploadFile("mem-only.png")
        val (reAddedFile, reAddedUrl) = harness.createUploadFile("re-added.png")
        val memDroppedArchive = harness.toolOutputStore.write(id, "dropped before checkpoint")
        val reAddedArchive = harness.toolOutputStore.write(id, "dropped then re-added")

        val session = ConversationSession(id, Conversation.ofId(id), this, harness.createStore(cleanupStore), {})
        harness.liveSessions[id] = session
        session.initialize(load = { null }, create = { Conversation.ofId(id, newConversation = true) })

        val nodeId = Uuid.random()
        // Added only in memory, then replaced before any checkpoint runs.
        session.update { it.upsertMessage(nodeId, archivedToolMessage("m1", memDroppedArchive, memDroppedUrl)) }
        val step1 = archivedToolMessage("c1", reAddedArchive, reAddedUrl)
        session.update { it.upsertMessage(nodeId, step1) }
        session.checkpoint(nodeId, step1)

        // Step 2 removes reAddedArchive/reAddedUrl, then Step 3 brings them back on an unselected branch.
        val step2 = UIMessage.assistant("plain step").copy(committedPartCount = 1, stepCount = 2)
        session.update { it.upsertMessage(nodeId, step2) }
        session.checkpoint(nodeId, step2)

        val restoredBranch = step1.copy(id = Uuid.random(), stopReason = AssistantStopReason.COMPLETED)
        session.update { current ->
            val target = current.messageNodes.single()
            current.copy(
                messageNodes = listOf(
                    target.copy(
                        messages = listOf(restoredBranch, step2.copy(stopReason = AssistantStopReason.COMPLETED)),
                        selectIndex = 1,
                    )
                )
            )
        }
        session.finishGeneration()

        assertFalse(memDroppedFile.exists())
        assertFalse(harness.archiveFile(id, memDroppedArchive.archiveId).exists())
        assertTrue(reAddedFile.exists())
        assertTrue(harness.archiveFile(id, reAddedArchive.archiveId).exists())
    }

    @Test
    fun `failed main transaction does not delete live attachment or archive even after restart`() = runTest {
        val harness = Harness(temporary.root)
        val cleanupStore = harness.newCleanupStore()
        val id = Uuid.random()
        val (liveFile, liveUrl) = harness.createUploadFile("still-committed.png")
        val liveArchive = harness.toolOutputStore.write(id, "still committed in sqlite")
        val committed = Conversation.ofId(
            id,
            messages = listOf(MessageNode.of(archivedToolMessage("c1", liveArchive, liveUrl))),
        )
        harness.storedConversations[id] = committed

        val writeFailure = IOException("sqlite commit aborted")
        var failWrite: Throwable? = writeFailure
        val session = ConversationSession(
            id,
            Conversation.ofId(id),
            this,
            harness.createStore(cleanupStore, failMainWrite = { failWrite }),
            {},
        )
        harness.liveSessions[id] = session
        session.initialize(load = { harness.storedConversations[id] })

        session.update { it.copy(messageNodes = listOf(MessageNode.of(UIMessage.user("replacement")))) }
        assertSame(writeFailure, runCatching { session.flush() }.exceptionOrNull())

        // Simulate process death right after the aborted SQLite write: committed DB row still owns both refs.
        harness.liveSessions.clear()
        val restartedStore = harness.newCleanupStore()
        assertTrue(restartedStore.reconcile(harness.environment()))
        assertTrue(liveFile.exists())
        assertTrue(harness.archiveFile(id, liveArchive.archiveId).exists())
        assertFalse(PendingReferenceCleanupStore.hasPendingFile(harness.noBackupDir))

        // And if the original process stayed alive and retried after disk recovered, removal now succeeds.
        failWrite = null
        harness.liveSessions[id] = session
        session.flush()
        assertFalse(liveFile.exists())
        assertFalse(harness.archiveFile(id, liveArchive.archiveId).exists())
    }

    @Test
    fun `deleted conversation crash recovers orphan archives while preserving shared attachments and reused conversation archives`() = runTest {
        val harness = Harness(temporary.root)
        val cleanupStore = harness.newCleanupStore()
        val deletedId = Uuid.random()
        val reusedId = Uuid.random()
        val otherId = Uuid.random()

        val (exclusiveFile, exclusiveUrl) = harness.createUploadFile("exclusive.png")
        val (sharedFile, sharedUrl) = harness.createUploadFile("shared-with-other.png")
        val deletedArchive = harness.toolOutputStore.write(deletedId, "deleted conv archive")
        val oldReusedArchive = harness.toolOutputStore.write(reusedId, "old incarnation archive")
        val newReusedArchive = harness.toolOutputStore.write(reusedId, "new incarnation archive")

        // Other conversation still references sharedUrl; reusedId was re-created with newReusedArchive after crash.
        harness.storedConversations[otherId] = Conversation.ofId(
            otherId,
            messages = listOf(MessageNode.of(UIMessage.user("keep").copy(parts = listOf(UIMessagePart.Image(sharedUrl))))),
        )
        harness.storedConversations[reusedId] = Conversation.ofId(
            reusedId,
            messages = listOf(MessageNode.of(archivedToolMessage("new", newReusedArchive))),
        )

        val t1 = cleanupStore.stageConversationDeletion(
            deletedId,
            setOf(exclusiveUrl, sharedUrl),
            setOf(deletedArchive.archiveId),
        )
        val t2 = cleanupStore.stageConversationDeletion(
            reusedId,
            emptySet(),
            setOf(oldReusedArchive.archiveId),
        )
        cleanupStore.releaseCommitStage(t1)
        cleanupStore.releaseCommitStage(t2)

        // Simulate crash before post-delete cleanup ran, then reconcile in a fresh process.
        val restarted = harness.newCleanupStore()
        assertTrue(restarted.reconcile(harness.environment()))

        assertFalse(exclusiveFile.exists())
        assertTrue("Shared attachment referenced by another conversation must be preserved", sharedFile.exists())
        assertFalse(File(harness.archivesDir, deletedId.toString()).exists())
        assertFalse(harness.archiveFile(reusedId, oldReusedArchive.archiveId).exists())
        assertTrue(harness.archiveFile(reusedId, newReusedArchive.archiveId).exists())
        assertFalse(PendingReferenceCleanupStore.hasPendingFile(harness.noBackupDir))
    }

    @Test fun `pending uploads never charge unrelated session opens or writes a database sweep`() = runTest {
        val files = temporary.newFolder("files")
        val noBackup = temporary.newFolder("private")
        val app = Mockito.mock(Context::class.java)
        Mockito.`when`(app.filesDir).thenReturn(files)
        Mockito.`when`(app.noBackupFilesDir).thenReturn(noBackup)
        val upload = files.resolve("upload/source").apply { parentFile!!.mkdirs(); writeText("source") }
        val url = "file://${upload.absolutePath}"
        val busy = AttachmentCopies()
        val drafts = ChatDraftManager(temporary.root.resolve("drafts"), backgroundScope)
        val owner = Uuid.random()
        val key = DraftKey.Conversation(Uuid.random())
        drafts.bindOwner(key, owner, ChatDraft(attachments = listOf(UIMessagePart.Image(url))))
        val journal = PendingReferenceCleanupStore.defaultFile(noBackup)
        PendingReferenceCleanupStore(journal).recordAttachments(setOf(url))
        HistoryDatabase().use { db ->
            db.create()
            val store = DatabaseConversationStore(app, backgroundScope, db.repo, busy, { emptySet() },
                drafts::allReferencedLocalFileUrls, { _, _ -> LiveArchiveState() }, { it.delete() }, { it })
            val input = HistoryInput(InputOrigin.User, listOf(UIMessagePart.Text("test")))
            val source = db.repo.insertConversation(Conversation.ofId(Uuid.random()).addCandidate(
                Uuid.random(), HistoryCandidate.input(input)))
            val totals = mutableListOf<Int>()
            suspend fun unrelated() {
                val before = db.integrityScans
                repeat(2) {
                    val row = db.repo.insertConversation(Conversation.ofId(Uuid.random()))
                    val session = ConversationSession(row.id, row, backgroundScope, store, {})
                    session.initialize()
                    session.update { it.copy(title = "unrelated") }
                    session.flush()
                    assertEquals("unrelated", db.repo.getConversationById(row.id)!!.title)
                }
                totals += db.integrityScans - before
                assertTrue(upload.exists() && journal.exists())
            }
            val baseline = db.integrityScans
            assertFalse(store.reconcilePendingReferenceCleanups())
            assertEquals(baseline, db.integrityScans)
            unrelated()
            drafts.discard(key)
            busy.copying {
                val beforeCopy = db.integrityScans
                assertFalse(store.reconcilePendingReferenceCleanups())
                assertEquals(beforeCopy, db.integrityScans)
                unrelated()
            }
            val where = "WHERE conversation_id = '${source.id}'"
            db.sql("CREATE TEMP TABLE saved AS SELECT payload FROM history_original $where")
            db.sql("UPDATE history_original SET payload = '{}' $where")
            assertFalse(store.reconcilePendingReferenceCleanups())
            unrelated()
            db.sql("UPDATE history_original SET payload = (SELECT payload FROM saved) $where")
            val before = db.integrityScans
            assertTrue(store.releaseUnreferencedAttachmentUrl(url))
            assertEquals(1, db.integrityScans - before)
            assertFalse(upload.exists() || journal.exists())
            assertEquals("unrelated sweeps for draft, copy, damaged row", listOf(0, 0, 0), totals)
        }
    }

    @Test fun `maintenance exceptions do not turn acknowledged writes into failures or force replay`() = runTest {
        val row = Conversation.ofId(Uuid.random())
        val store = FakeConversationStore(row)
        val session = ConversationSession(row.id, row, backgroundScope, store, {})
        session.initialize()
        var attempts = 0
        store.afterCommit = { if (++attempts == 1) throw IOException("journal unavailable") }
        session.update { it.copy(title = "committed") }
        assertEquals("committed", session.flush().title)
        assertEquals(store.persisted, session.revisions.value.conversation)
        session.flush()
        assertEquals(2, attempts)
        assertEquals(1, store.writes.size)
    }

    @Test fun `maintenance probe errors and cancellations are distinct from read failures`() = runTest {
        val row = Conversation.ofId(Uuid.random())
        val store = FakeConversationStore(row)
        var attempts = 0
        val broken = object : ConversationStore by store {
            override suspend fun hasPendingMaintenance(conversationId: Uuid): Boolean = throw IOException("index")
        }
        store.afterCommit = { if (++attempts == 1) throw IOException("journal") }
        val session = ConversationSession(row.id, row, backgroundScope, broken, {})
        session.initialize()
        assertEquals(row, session.revisions.value.conversation)
        assertTrue(session.existsInDatabase)
        session.flush()
        assertEquals(2, attempts)
        store.afterCommit = { throw CancellationException("stopped") }
        session.update { it.copy(title = "saved") }
        assertTrue(runCatching { session.flush() }.exceptionOrNull() is CancellationException)
        store.afterCommit = {}
        session.flush()
        assertEquals("saved", session.revisions.value.conversation.title)
        assertEquals(1, store.writes.size)
    }

    @Test fun `unwritable journal neither strands a SQL guard nor drops its next retry`() = runTest {
        val harness = Harness(temporary.root)
        val cleanup = harness.newCleanupStore()
        val blocked = PendingReferenceCleanupStore.defaultFile(harness.noBackupDir).parentFile!!
        blocked.writeText("not a directory")
        val id = Uuid.random()
        val (first, a) = harness.createUploadFile("a.png")
        val (second, b) = harness.createUploadFile("b.png")
        val edit = cleanup.stageBeforeCommit(id, RemovedConversationReferences(setOf(a)))
        val deletion = cleanup.stageConversationDeletion(id, setOf(b), emptySet())
        assertFalse(cleanup.reconcile(harness.environment()))
        assertTrue(blocked.delete())
        assertFalse(cleanup.reconcile(harness.environment()))
        assertTrue(first.exists() && second.exists())
        cleanup.releaseCommitStage(edit)
        assertFalse(cleanup.reconcile(harness.environment()))
        assertFalse(first.exists())
        assertTrue(second.exists())
        cleanup.releaseCommitStage(deletion)
        assertTrue(cleanup.reconcile(harness.environment()))
        assertFalse(second.exists())
        assertFalse(harness.newCleanupStore().hasAnyPending())
    }

    @Test
    fun `pending index alone never licenses deletion and corrupted journal fails closed while propagating cancellation`() = runTest {
        val harness = Harness(temporary.root)
        val id = Uuid.random()
        val (unrecordedFile, _) = harness.createUploadFile("unrecorded.png")
        val unrecordedArchive = harness.toolOutputStore.write(id, "unrecorded archive")
        harness.pendingIndexes += id.toString()

        // 1. Even with pendingIndexes present and conversation absent from DB, nothing unrecorded is touched.
        val cleanStore = harness.newCleanupStore()
        assertTrue(cleanStore.reconcile(harness.environment()))
        assertTrue(unrecordedFile.exists())
        assertTrue(harness.archiveFile(id, unrecordedArchive.archiveId).exists())

        // 2. Corrupted pending.json is quarantined without deleting files or crashing startup.
        val journalFile = PendingReferenceCleanupStore.defaultFile(harness.noBackupDir)
        journalFile.parentFile?.mkdirs()
        journalFile.writeText("{corrupted-json")
        val damagedStore = harness.newCleanupStore()
        assertTrue(damagedStore.reconcile(harness.environment()))
        assertTrue(unrecordedFile.exists())
        assertTrue(harness.archiveFile(id, unrecordedArchive.archiveId).exists())
        assertTrue(File(journalFile.parentFile, "pending.json.corrupt").isFile)

        // 3. Coroutine cancellation during reconciliation propagates without being swallowed.
        val (_, cancelUrl) = harness.createUploadFile("cancel.png")
        damagedStore.recordAttachments(setOf(cancelUrl))
        val cancellation = CancellationException("cancelled")
        val cancellingEnv = object : ReferenceCleanupEnvironment by harness.environment() {
            override suspend fun settingsReferencedUrls(): Set<String> = throw cancellation
        }
        val thrown = runCatching { damagedStore.reconcile(cancellingEnv) }.exceptionOrNull()
        assertTrue(thrown is CancellationException && (thrown === cancellation || thrown.cause === cancellation))
    }

    @Test
    fun `retrieved unsent supplement image survives normal draft restore remove and replace until last reference ends`() = runTest {
        val harness = Harness(temporary.root)
        val cleanupStore = harness.newCleanupStore()
        val convId = Uuid.random()
        val (suppFile, suppUrl) = harness.createUploadFile("returned-supplement.png", "png-bytes")
        val (replacementFile, replacementUrl) = harness.createUploadFile("replacement.png", "new-bytes")

        val question = me.rerere.rikkahub.data.model.HistoryCandidate.input(
            me.rerere.rikkahub.data.model.HistoryInput(
                me.rerere.rikkahub.data.model.InputOrigin.User,
                listOf(UIMessagePart.Text("Q1")),
            )
        )
        val source = me.rerere.ai.provider.ProviderSetting.OpenAI().executionSource(me.rerere.ai.provider.Model(modelId = "m"))
        val start = me.rerere.rikkahub.data.model.ExecutionStart(convId, source, 1, "bk")
        val returnedInput = me.rerere.rikkahub.data.model.HistoryInput(
            me.rerere.rikkahub.data.model.InputOrigin.User,
            listOf(UIMessagePart.Text("carry this"), UIMessagePart.Image(suppUrl)),
        )
        val answer = me.rerere.rikkahub.data.model.HistoryCandidate.answer(question.id)
            .append(start)
            .copy(pending = listOf(me.rerere.rikkahub.data.model.PendingSupplement(returnedInput, start.id, returned = true)))
        val initial = Conversation.ofId(
            convId,
            messages = listOf(
                MessageNode(candidates = listOf(question)),
                MessageNode(candidates = listOf(answer)),
            ),
        )
        harness.storedConversations[convId] = initial

        val draftManager = ChatDraftManager(
            storageFile = File(temporary.root, "drafts.json"),
            scope = backgroundScope,
            ioDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
        )
        draftManager.setOrphanAttachmentHandler { orphans ->
            kotlinx.coroutines.runBlocking {
                cleanupStore.recordAttachments(orphans)
                cleanupStore.reconcile(harness.environment())
            }
        }
        val key = DraftKey.Conversation(convId)
        val owner1 = Uuid.random()
        draftManager.attachAndRestore(key, owner1)

        // 1. Retrieve returned supplement into empty input, leave page so it becomes a normal draft.
        val input1 = me.rerere.rikkahub.ui.hooks.ChatInputState()
        input1.setContents(returnedInput.parts)
        draftManager.update(key, owner1, input1.toDraft())
        harness.draftUrls.clear()
        harness.draftUrls.addAll(draftManager.allReferencedLocalFileUrls())
        draftManager.detach(key, owner1, input1.toDraft())
        testScheduler.advanceUntilIdle()
        assertTrue(suppFile.exists())

        // 2. Reopen page as normal draft, restore into input, remove and replace the image.
        val owner2 = Uuid.random()
        val restored = checkNotNull(draftManager.attachAndRestore(key, owner2))
        val input2 = me.rerere.rikkahub.ui.hooks.ChatInputState()
        input2.restoreDraft(restored, canRestoreEditing = { false })
        assertEquals(null, input2.editingMessage)
        input2.setContents(listOf(UIMessagePart.Text("replaced"), UIMessagePart.Image(replacementUrl)))
        harness.draftUrls.clear()
        harness.draftUrls.addAll(draftManager.allReferencedLocalFileUrls())
        draftManager.update(key, owner2, input2.toDraft())
        harness.draftUrls.clear()
        harness.draftUrls.addAll(draftManager.allReferencedLocalFileUrls())
        testScheduler.advanceUntilIdle()

        // Candidate still holds the returned supplement -> physical file MUST survive!
        assertTrue("Returned supplement file must stay on disk while candidate references it", suppFile.exists())
        assertTrue(replacementFile.exists())

        // The original must independently protect the file after the normal draft lets go.
        cleanupStore.recordAttachments(setOf(suppUrl))
        assertTrue(cleanupStore.reconcile(harness.environment()))
        assertTrue(suppFile.exists())

        // Returned inputs are NOT forked. Reuse the retrieved attachment in a real subsequent
        // input and copy via the same v2 fork transformation as the conversation store.
        val reused = me.rerere.rikkahub.data.model.HistoryCandidate.input(returnedInput.copy(id = Uuid.random()))
        val withReuse = initial.addCandidate(Uuid.random(), reused)
        harness.storedConversations[convId] = withReuse
        val forkCopyFile = File(harness.uploadsDir, "fork-copy.png")
        val forkCopyUrl = "file://${forkCopyFile.absolutePath}"
        val forkConv = checkNotNull(withReuse.fork(reused.id, emptySet()) { url ->
            assertEquals(suppUrl, url)
            suppFile.copyTo(forkCopyFile)
            forkCopyUrl
        })
        assertEquals(setOf(forkCopyUrl), forkConv.attachmentUrls())
        assertEquals("png-bytes", forkCopyFile.readText())
        harness.storedConversations[forkConv.id] = forkConv
        harness.storedConversations.remove(convId)
        val stageToken = cleanupStore.stageConversationDeletion(convId, setOf(suppUrl), emptySet())
        cleanupStore.releaseCommitStage(stageToken)
        assertTrue(cleanupStore.reconcile(harness.environment()))
        assertFalse("Physical file must be deleted once last reference is removed", suppFile.exists())
        assertTrue("Forked conversation's independent file must remain intact", forkCopyFile.exists())

        harness.storedConversations.remove(forkConv.id)
        cleanupStore.recordAttachments(setOf(forkCopyUrl))
        assertTrue(cleanupStore.reconcile(harness.environment()))
        assertFalse(forkCopyFile.exists())

        // 5. Removing replacement from draft deletes the unshared temporary replacement file.
        val discarded = draftManager.discard(key)
        harness.draftUrls.clear()
        cleanupStore.recordAttachments(discarded)
        assertTrue(cleanupStore.reconcile(harness.environment()))
        assertFalse(replacementFile.exists())
    }

    @Test
    fun `withdrawing unshared vs shared pending supplement through commitOriginal cleans only unshared file`() = runTest {
        val harness = Harness(temporary.root)
        val cleanupStore = harness.newCleanupStore()
        val id = Uuid.random()
        val (exclusiveFile, exclusiveUrl) = harness.createUploadFile("pending-only.png", "only")
        val (sharedFile, sharedUrl) = harness.createUploadFile("pending-shared.png", "shared")

        val question = me.rerere.rikkahub.data.model.HistoryCandidate.input(
            me.rerere.rikkahub.data.model.HistoryInput(
                me.rerere.rikkahub.data.model.InputOrigin.User,
                listOf(UIMessagePart.Text("Q1"), UIMessagePart.Image(sharedUrl)),
            )
        )
        val provider = me.rerere.ai.provider.ProviderSetting.OpenAI()
        val model = me.rerere.ai.provider.Model(modelId = "m")
        val baseConv = Conversation.ofId(id, messages = listOf(MessageNode(candidates = listOf(question))))
        val (started, target) = baseConv.startOriginalTurn(
            Uuid.random(),
            null,
            provider.executionSource(model),
            approval = false,
            breakpoint = false,
        )
        harness.storedConversations[id] = started

        val baseStore = harness.createStore(cleanupStore)
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, baseStore, {})
        harness.liveSessions[id] = session
        session.initialize(load = { harness.storedConversations[id] })

        val added = checkNotNull(session.commitSupplement(ConversationAction.Supplement(
            target,
            listOf(UIMessagePart.Image(exclusiveUrl), UIMessagePart.Image(sharedUrl)),
        )))
        assertTrue(exclusiveFile.exists())
        assertTrue(sharedFile.exists())

        // Withdraw the supplement (turn == null => USER_EDIT triggers immediate post-write reference cleanup).
        assertNotNull(session.commitSupplement(ConversationAction.Supplement(target, null, added)))
        assertFalse("Unshared withdrawn supplement attachment must be physically deleted", exclusiveFile.exists())
        assertTrue("Attachment still referenced by opening question must stay on disk", sharedFile.exists())
    }
}
