package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.uuid.Uuid

private const val CLEANUP_TAG = "ReferenceCleanup"

internal fun resolveManagedUploadFile(uploadsDir: File, url: String): File? {
    if (!url.startsWith("file://")) return null
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.scheme != "file" || !uri.rawAuthority.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) {
        return null
    }
    val rawPath = uri.rawPath ?: return null
    if (url != "file://$rawPath") return null
    val decodedPath = uri.path ?: return null
    val file = File(decodedPath)
    if (file.path != decodedPath || file.parentFile != uploadsDir) return null
    if (Files.isSymbolicLink(file.toPath())) return null
    val canonicalUploads = uploadsDir.canonicalFile
    if (file.canonicalFile != File(canonicalUploads, file.name)) return null
    return file
}

data class LiveArchiveState(
    val busy: Boolean = false,
    val referencedArchiveIds: Set<String> = emptySet(),
)

interface ReferenceCleanupEnvironment {
    val uploadsDir: File
    val uploadsBusy: Boolean get() = false

    suspend fun settingsReferencedUrls(): Set<String>
    suspend fun databaseFileReferences(urls: Set<String>): Set<String>
    fun liveMemoryFileReferences(): Set<String>
    suspend fun deleteUploadedFile(file: File): Boolean

    suspend fun conversationExistsInDatabase(conversationId: Uuid): Boolean
    suspend fun hasDatabaseArchiveReference(conversationId: Uuid, archiveId: String): Boolean
    fun liveArchiveState(conversationId: Uuid, activeFlushConversationId: Uuid?): LiveArchiveState
    suspend fun deleteArchives(conversationId: Uuid, archiveIds: Set<String>): Boolean
    suspend fun listStoredArchiveIds(conversationId: Uuid): Set<String>?
    suspend fun hasCompleteReadableNodes(conversationId: Uuid): Boolean
    suspend fun deleteConversationArchives(conversationId: Uuid): Boolean
}

@Serializable
private data class PendingCleanupPayload(
    val version: Int = CURRENT_PAYLOAD_VERSION,
    val attachmentUrls: Set<String> = emptySet(),
    val conversationArchives: Map<String, Set<String>> = emptyMap(),
    val deletedConversationArchives: Set<String> = emptySet(),
)

private const val CURRENT_PAYLOAD_VERSION = 1

/**
 * Durable, cross-process journal for deferred attachment (`upload/`) and tool archive (`ToolOutputStore`)
 * cleanup. Completely independent of `message_fts_pending`: an FTS marker never authorizes deletion, and an
 * completed FTS repair never discards unfinished file or archive checks.
 */
class PendingReferenceCleanupStore(
    private val storageFile: File,
    private val json: Json = JsonInstant,
) {
    private class StagedCommit(
        val conversationId: String,
        val attachmentUrls: Set<String>,
        val archiveIds: Set<String>,
        val deleteConversation: Boolean,
    )

    private val mutex = Mutex()
    private var loaded = false
    private var journalDirty = false
    private var nextRevision = 1L
    private var nextStageToken = 1L
    private val attachmentRevisions = LinkedHashMap<String, Long>()
    private val archiveRevisions = LinkedHashMap<String, LinkedHashMap<String, Long>>()
    private val deletedConversationRevisions = LinkedHashMap<String, Long>()
    private val inFlightCommits = LinkedHashMap<Long, StagedCommit>()

    suspend fun stageBeforeCommit(
        conversationId: Uuid,
        removed: RemovedConversationReferences,
    ): Long? = withContext(Dispatchers.IO) {
        val validArchives = removed.archiveIds.filterTo(LinkedHashSet(), ::isValidToolArchiveId)
        if (removed.attachmentUrls.isEmpty() && validArchives.isEmpty()) return@withContext null
        stage(StagedCommit(conversationId.toString(), removed.attachmentUrls, validArchives, deleteConversation = false))
    }

    suspend fun stageConversationDeletion(
        conversationId: Uuid,
        attachmentUrls: Set<String>,
        archiveIds: Set<String>,
    ): Long = withContext(Dispatchers.IO) {
        val validArchives = archiveIds.filterTo(LinkedHashSet(), ::isValidToolArchiveId)
        stage(StagedCommit(conversationId.toString(), attachmentUrls, validArchives, deleteConversation = true))
    }

    private suspend fun stage(commit: StagedCommit): Long = mutex.withLock {
        ensureLoadedLocked()
        recordCandidatesLocked(commit.conversationId, commit.attachmentUrls, commit.archiveIds, commit.deleteConversation)
        try {
            writePayloadDurablyLocked()
        } catch (e: IOException) {
            // The journal is auxiliary. Protect this SQL write in memory and retry persistence
            // on the next sweep. Never strand a stage whose caller didn't receive its token.
            logWarn("Pending cleanup journal unavailable: ${e.javaClass.simpleName}")
        }
        val token = nextStageToken++
        inFlightCommits[token] = commit
        token
    }

    suspend fun releaseCommitStage(token: Long?) {
        if (token == null) return
        mutex.withLock {
            inFlightCommits.remove(token)
        }
    }

    /** Ensure [removed] is recorded without rewriting disk if all items are already queued. */
    suspend fun ensureRecorded(
        conversationId: Uuid,
        removed: RemovedConversationReferences,
    ) = withContext(Dispatchers.IO) {
        val validArchives = removed.archiveIds.filterTo(LinkedHashSet(), ::isValidToolArchiveId)
        if (removed.attachmentUrls.isEmpty() && validArchives.isEmpty()) return@withContext
        mutex.withLock {
            ensureLoadedLocked()
            val convKey = conversationId.toString()
            val existingArchives = archiveRevisions[convKey]
            val missingUrls = removed.attachmentUrls.filterNot { it in attachmentRevisions }.toSet()
            val missingArchives = validArchives.filterNot { existingArchives?.containsKey(it) == true }.toSet()
            if (missingUrls.isEmpty() && missingArchives.isEmpty()) return@withLock
            recordCandidatesLocked(convKey, missingUrls, missingArchives, deleteConversation = false)
            writePayloadDurablyLocked()
        }
    }

    suspend fun recordAttachments(urls: Set<String>) = withContext(Dispatchers.IO) {
        if (urls.isEmpty()) return@withContext
        mutex.withLock {
            ensureLoadedLocked()
            val rev = nextRevision++
            for (url in urls) {
                attachmentRevisions[url] = rev
            }
            writePayloadDurablyLocked()
        }
    }

    suspend fun hasPendingFor(conversationId: Uuid): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                ensureLoadedLocked()
            } catch (_: IOException) {
                return@withLock true
            }
            val key = conversationId.toString()
            // Shared uploads have no conversation owner. Startup and explicit last-reference
            // releases retry them, not a reader opening an unrelated conversation.
            !archiveRevisions[key].isNullOrEmpty() || key in deletedConversationRevisions
        }
    }

    suspend fun hasAnyPending(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                ensureLoadedLocked()
            } catch (_: IOException) {
                return@withLock true
            }
            attachmentRevisions.isNotEmpty() ||
                archiveRevisions.values.any { it.isNotEmpty() } ||
                deletedConversationRevisions.isNotEmpty()
        }
    }

    suspend fun reconcile(
        env: ReferenceCleanupEnvironment,
        scopeConversationId: Uuid? = null,
        activeFlushConversationId: Uuid? = null,
        // Only startup sweeps the journal. A scoped flush owns precisely the URLs it dropped.
        uploads: Set<String>? = if (scopeConversationId == null) null else emptySet(),
    ): Boolean = withContext(Dispatchers.IO) {
        val scopeKey = scopeConversationId?.toString()
        val uploadsOnly = scopeKey == null && uploads != null
        var deferredByInFlight = false
        val attachmentsToCheck: Map<String, Long>
        val archivesToCheck: Map<String, Map<String, Long>>
        val deletedConvsToCheck: Map<String, Long>

        mutex.withLock {
            try {
                ensureLoadedLocked()
                if (journalDirty) writePayloadDurablyLocked()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logWarn("Cannot synchronize pending cleanup journal: ${e.javaClass.simpleName}")
                return@withContext false
            }

            val inFlightUrls = HashSet<String>()
            val inFlightArchives = HashMap<String, MutableSet<String>>()
            val inFlightDeletedConvs = HashSet<String>()
            for (staged in inFlightCommits.values) {
                inFlightUrls.addAll(staged.attachmentUrls)
                if (staged.archiveIds.isNotEmpty()) {
                    inFlightArchives.getOrPut(staged.conversationId) { HashSet() }.addAll(staged.archiveIds)
                }
                if (staged.deleteConversation) {
                    inFlightDeletedConvs.add(staged.conversationId)
                }
            }

            attachmentsToCheck = LinkedHashMap<String, Long>().apply {
                for (url in uploads ?: attachmentRevisions.keys) {
                    val rev = attachmentRevisions[url] ?: continue
                    if (url in inFlightUrls) deferredByInFlight = true else put(url, rev)
                }
            }
            archivesToCheck = if (uploadsOnly) emptyMap() else LinkedHashMap<String, Map<String, Long>>().apply {
                for ((convId, entries) in archiveRevisions) {
                    if (scopeKey != null && convId != scopeKey) continue
                    val blocked = inFlightArchives[convId].orEmpty()
                    val filtered = LinkedHashMap<String, Long>()
                    for ((archId, rev) in entries) {
                        if (archId in blocked || convId in inFlightDeletedConvs) {
                            deferredByInFlight = true
                        } else {
                            filtered[archId] = rev
                        }
                    }
                    if (filtered.isNotEmpty()) put(convId, filtered)
                }
            }
            deletedConvsToCheck = if (uploadsOnly) emptyMap() else LinkedHashMap<String, Long>().apply {
                for ((convId, rev) in deletedConversationRevisions) {
                    if (scopeKey != null && convId != scopeKey) continue
                    if (convId in inFlightDeletedConvs) deferredByInFlight = true else put(convId, rev)
                }
            }
        }

        if (attachmentsToCheck.isEmpty() && archivesToCheck.isEmpty() && deletedConvsToCheck.isEmpty()) {
            return@withContext !deferredByInFlight
        }

        var allComplete = !deferredByInFlight
        val ackedAttachments = LinkedHashMap<String, Long>()
        val ackedArchives = LinkedHashMap<Pair<String, String>, Long>()
        val ackedDeletedConvs = LinkedHashMap<String, Long>()

        if (attachmentsToCheck.isNotEmpty() && env.uploadsBusy) {
            // Defer instead of decoding every history while a copy already blocks reclamation.
            allComplete = false
        } else if (attachmentsToCheck.isNotEmpty()) {
            val settingsUrls = try {
                env.settingsReferencedUrls()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logWarn("Deferring attachment check because settings are unavailable: ${e.javaClass.simpleName}")
                allComplete = false
                null
            }
            if (settingsUrls != null) {
                // A live owner is enough to defer. Check again after SQL before deleting:
                // a draft or queue may have acquired the file during a long integrity read.
                val checked = try {
                    val held = env.liveMemoryFileReferences()
                    val candidates = attachmentsToCheck.keys - settingsUrls - held
                    val referenced = if (candidates.isEmpty()) emptySet() else env.databaseFileReferences(candidates)
                    held to referenced
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    allComplete = false
                    null
                }
                for ((url, rev) in attachmentsToCheck) {
                    currentCoroutineContext().ensureActive()
                    val resolvedFile = try {
                        resolveManagedUploadFile(env.uploadsDir, url)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        allComplete = false
                        continue
                    }
                    if (resolvedFile == null || url in settingsUrls) {
                        ackedAttachments[url] = rev
                        continue
                    }
                    val (held, referenced) = checked ?: continue
                    if (url in held) {
                        allComplete = false
                        continue
                    }
                    if (url in referenced) {
                        ackedAttachments[url] = rev
                        continue
                    }
                    val liveMemory = try {
                        env.liveMemoryFileReferences()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        allComplete = false
                        continue
                    }
                    if (url in liveMemory) {
                        // Transiently held in memory (session, queue, draft, or fork); retain and recheck later.
                        allComplete = false
                        continue
                    }
                    val deleted = try {
                        env.deleteUploadedFile(resolvedFile)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                    if (deleted) {
                        ackedAttachments[url] = rev
                    } else {
                        allComplete = false
                    }
                }
            }
        }

        for ((rawConvId, rev) in deletedConvsToCheck) {
            currentCoroutineContext().ensureActive()
            val convId = Uuid.parseOrNull(rawConvId)
            if (convId == null) {
                ackedDeletedConvs[rawConvId] = rev
                continue
            }
            if (env.liveArchiveState(convId, activeFlushConversationId).busy) {
                allComplete = false
                continue
            }
            val existsInDb = try {
                env.conversationExistsInDatabase(convId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                allComplete = false
                continue
            }
            val liveAfter = env.liveArchiveState(convId, activeFlushConversationId)
            if (liveAfter.busy) {
                allComplete = false
                continue
            }
            if (!existsInDb && liveAfter.referencedArchiveIds.isEmpty()) {
                val deleted = try {
                    env.deleteConversationArchives(convId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (deleted) {
                    ackedDeletedConvs[rawConvId] = rev
                    archivesToCheck[rawConvId]?.forEach { (archId, archRev) ->
                        ackedArchives[rawConvId to archId] = archRev
                    }
                } else {
                    allComplete = false
                }
            } else {
                // Conversation row still exists (rollback or reused blank-chat ID): never nuke directory blindly.
                val completeNodes = try {
                    env.hasCompleteReadableNodes(convId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!completeNodes) {
                    if (existsInDb) ackedDeletedConvs[rawConvId] = rev else allComplete = false
                    continue
                }
                val storedIds = try {
                    env.listStoredArchiveIds(convId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (storedIds == null) {
                    allComplete = false
                    continue
                }
                var convClean = true
                for (archId in storedIds) {
                    currentCoroutineContext().ensureActive()
                    val inDb = try {
                        env.hasDatabaseArchiveReference(convId, archId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        convClean = false
                        continue
                    }
                    if (inDb) continue
                    val latestLive = env.liveArchiveState(convId, activeFlushConversationId)
                    if (latestLive.busy || archId in latestLive.referencedArchiveIds) {
                        convClean = false
                        continue
                    }
                    val deleted = try {
                        env.deleteArchives(convId, setOf(archId))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                    if (!deleted) convClean = false
                }
                if (convClean) {
                    ackedDeletedConvs[rawConvId] = rev
                } else {
                    allComplete = false
                }
            }
        }

        for ((rawConvId, entries) in archivesToCheck) {
            val remaining = entries.filterKeys { (rawConvId to it) !in ackedArchives }
            if (remaining.isEmpty()) continue
            val convId = Uuid.parseOrNull(rawConvId)
            if (convId == null) {
                remaining.forEach { (archId, archRev) -> ackedArchives[rawConvId to archId] = archRev }
                continue
            }
            if (env.liveArchiveState(convId, activeFlushConversationId).busy) {
                allComplete = false
                continue
            }
            for ((archiveId, rev) in remaining) {
                currentCoroutineContext().ensureActive()
                if (!isValidToolArchiveId(archiveId)) {
                    ackedArchives[rawConvId to archiveId] = rev
                    continue
                }
                val inDb = try {
                    env.hasDatabaseArchiveReference(convId, archiveId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    allComplete = false
                    continue
                }
                if (inDb) {
                    ackedArchives[rawConvId to archiveId] = rev
                    continue
                }
                val latestLive = env.liveArchiveState(convId, activeFlushConversationId)
                if (latestLive.busy || archiveId in latestLive.referencedArchiveIds) {
                    allComplete = false
                    continue
                }
                val deleted = try {
                    env.deleteArchives(convId, setOf(archiveId))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (deleted) {
                    ackedArchives[rawConvId to archiveId] = rev
                } else {
                    allComplete = false
                }
            }
        }

        if (ackedAttachments.isNotEmpty() || ackedArchives.isNotEmpty() || ackedDeletedConvs.isNotEmpty()) {
            val persisted = mutex.withLock {
                var mutated = false
                for ((url, rev) in ackedAttachments) {
                    if (attachmentRevisions[url] == rev) {
                        attachmentRevisions.remove(url)
                        mutated = true
                    }
                }
                for ((key, rev) in ackedArchives) {
                    val (convId, archId) = key
                    val map = archiveRevisions[convId] ?: continue
                    if (map[archId] == rev) {
                        map.remove(archId)
                        if (map.isEmpty()) archiveRevisions.remove(convId)
                        mutated = true
                    }
                }
                for ((convId, rev) in ackedDeletedConvs) {
                    if (deletedConversationRevisions[convId] == rev) {
                        deletedConversationRevisions.remove(convId)
                        mutated = true
                    }
                }
                if (!mutated) {
                    true
                } else {
                    try {
                        writePayloadDurablyLocked()
                        true
                    } catch (e: Exception) {
                        logWarn("Failed to persist cleanup acknowledgement: ${e.javaClass.simpleName}")
                        false
                    }
                }
            }
            if (!persisted) allComplete = false
        }

        allComplete
    }

    private fun recordCandidatesLocked(
        conversationId: String,
        attachmentUrls: Set<String>,
        archiveIds: Set<String>,
        deleteConversation: Boolean,
    ) {
        val rev = nextRevision++
        for (url in attachmentUrls) {
            attachmentRevisions[url] = rev
        }
        if (archiveIds.isNotEmpty()) {
            val target = archiveRevisions.getOrPut(conversationId) { LinkedHashMap() }
            for (archId in archiveIds) {
                target[archId] = rev
            }
        }
        if (deleteConversation) {
            deletedConversationRevisions[conversationId] = rev
        }
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        if (!storageFile.exists()) {
            loaded = true
            return
        }
        if (!storageFile.isFile) {
            quarantineCorruptJournalLocked("Pending cleanup path is not a regular file")
            loaded = true
            return
        }
        val raw = storageFile.readText(Charsets.UTF_8)
        if (raw.isBlank()) {
            try {
                storageFile.delete()
            } catch (_: Exception) {
            }
            loaded = true
            return
        }
        val payload = try {
            json.decodeFromString<PendingCleanupPayload>(raw)
        } catch (_: IllegalArgumentException) {
            // Fail closed: never guess deletions from malformed journal data.
            quarantineCorruptJournalLocked("Malformed pending cleanup journal isolated")
            loaded = true
            return
        }
        if (payload.version != CURRENT_PAYLOAD_VERSION) {
            quarantineCorruptJournalLocked("Unsupported pending cleanup journal version ${payload.version}")
            loaded = true
            return
        }
        val initialRev = nextRevision++
        for (url in payload.attachmentUrls) {
            if (url.startsWith("file://")) attachmentRevisions[url] = initialRev
        }
        for ((convId, ids) in payload.conversationArchives) {
            if (Uuid.parseOrNull(convId) == null) continue
            val valid = ids.filter(::isValidToolArchiveId)
            if (valid.isNotEmpty()) {
                val map = archiveRevisions.getOrPut(convId) { LinkedHashMap() }
                for (id in valid) map[id] = initialRev
            }
        }
        for (convId in payload.deletedConversationArchives) {
            if (Uuid.parseOrNull(convId) != null) {
                deletedConversationRevisions[convId] = initialRev
            }
        }
        loaded = true
    }

    private fun quarantineCorruptJournalLocked(reason: String) {
        logWarn(reason)
        val quarantine = File(storageFile.parentFile, "${storageFile.name}.corrupt")
        try {
            if (!storageFile.renameTo(quarantine)) {
                storageFile.copyTo(quarantine, overwrite = true)
                storageFile.delete()
            }
        } catch (_: Exception) {
        }
        attachmentRevisions.clear()
        archiveRevisions.clear()
        deletedConversationRevisions.clear()
    }

    private fun writePayloadDurablyLocked() {
        journalDirty = true
        persistPayloadLocked()
        journalDirty = false
    }

    private fun persistPayloadLocked() {
        val parent = storageFile.parentFile
        val tmpFile = File(parent, "${storageFile.name}.tmp")
        val hasWork = attachmentRevisions.isNotEmpty() ||
            archiveRevisions.values.any { it.isNotEmpty() } ||
            deletedConversationRevisions.isNotEmpty()
        if (!hasWork) {
            if (tmpFile.exists()) tmpFile.delete()
            if (storageFile.exists() && (!storageFile.delete() || storageFile.exists())) {
                throw IOException("Cannot clear completed cleanup journal")
            }
            return
        }
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw IOException("Cannot create cleanup journal directory")
        }
        val payload = PendingCleanupPayload(
            version = CURRENT_PAYLOAD_VERSION,
            attachmentUrls = attachmentRevisions.keys.toSet(),
            conversationArchives = archiveRevisions
                .filterValues { it.isNotEmpty() }
                .mapValues { (_, ids) -> ids.keys.toSet() },
            deletedConversationArchives = deletedConversationRevisions.keys.toSet(),
        )
        val bytes = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        FileOutputStream(tmpFile).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        try {
            Files.move(
                tmpFile.toPath(),
                storageFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tmpFile.toPath(),
                storageFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun logWarn(message: String) {
        try {
            Log.w(CLEANUP_TAG, message)
        } catch (_: Exception) {
        }
    }

    companion object {
        fun defaultFile(noBackupFilesDir: File): File =
            File(noBackupFilesDir, "conversation-cleanup/pending.json")

        fun hasPendingFile(noBackupFilesDir: File): Boolean =
            defaultFile(noBackupFilesDir).isFile
    }
}
