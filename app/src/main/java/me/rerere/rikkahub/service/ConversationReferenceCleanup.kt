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
import me.rerere.ai.ui.ToolOutputArchiveMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.forEachStoredParts
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.storedFileUrls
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

data class RemovedConversationReferences(
    val attachmentUrls: Set<String> = emptySet(),
    val archiveIds: Set<String> = emptySet(),
) {
    val isEmpty: Boolean
        get() = attachmentUrls.isEmpty() && archiveIds.isEmpty()

    operator fun plus(other: RemovedConversationReferences): RemovedConversationReferences = when {
        other.isEmpty -> this
        isEmpty -> other
        else -> RemovedConversationReferences(
            attachmentUrls = attachmentUrls + other.attachmentUrls,
            archiveIds = archiveIds + other.archiveIds,
        )
    }

    fun excludingLive(current: Conversation): RemovedConversationReferences = when {
        isEmpty -> this
        else -> RemovedConversationReferences(
            attachmentUrls = if (attachmentUrls.isEmpty()) emptySet() else attachmentUrls - current.attachmentUrls(),
            archiveIds = if (archiveIds.isEmpty()) emptySet() else archiveIds - current.toolArchiveIds(),
        )
    }
}

internal fun isValidToolArchiveId(value: String): Boolean =
    ToolOutputStore.isValidArchiveId(value)

internal fun List<UIMessagePart>.toolArchiveIds(): Set<String> = buildSet {
    for (part in this@toolArchiveIds) {
        when (part) {
            is UIMessagePart.Text -> part.metadataAs<ToolOutputArchiveMetadata>()?.archiveId
                ?.takeIf(::isValidToolArchiveId)
                ?.let(::add)
            is UIMessagePart.Tool -> addAll(part.output.toolArchiveIds())
            else -> Unit
        }
    }
}

internal fun Conversation.attachmentUrls(): Set<String> = storedFileUrls()

internal fun Conversation.toolArchiveIds(): Set<String> = buildSet {
    for (node in messageNodes) node.forEachStoredParts { addAll(it.toolArchiveIds()) }
}

private fun MessageNode.collectReferences(
    attachments: MutableSet<String>,
    archives: MutableSet<String>,
) {
    forEachStoredParts { parts ->
        attachments.addAll(parts.localFileUrls())
        archives.addAll(parts.toolArchiveIds())
    }
}

private fun MessageNode.sameStoredContent(other: MessageNode) = this === other ||
    if (candidates == null) other.candidates == null && messages === other.messages else candidates === other.candidates

/**
 * Exact set difference `(previous.refs - current.refs)` that skips unchanged [MessageNode]s in O(1),
 * so streaming updates on long conversations do not rescan historical nodes.
 */
internal fun diffRemovedReferences(
    previous: Conversation?,
    current: Conversation,
): RemovedConversationReferences {
    val beforeNodes = previous?.messageNodes.orEmpty()
    val afterNodes = current.messageNodes
    if (beforeNodes.isEmpty() || beforeNodes === afterNodes) return RemovedConversationReferences()

    val candidateAttachments = LinkedHashSet<String>()
    val candidateArchives = LinkedHashSet<String>()

    val aligned = beforeNodes.size == afterNodes.size &&
        beforeNodes.indices.all { beforeNodes[it].id == afterNodes[it].id }
    if (aligned) {
        for (index in beforeNodes.indices) {
            val oldNode = beforeNodes[index]
            val newNode = afterNodes[index]
            if (oldNode.sameStoredContent(newNode)) continue
            diffSingleNode(oldNode, newNode, candidateAttachments, candidateArchives)
        }
    } else {
        val afterById = HashMap<Uuid, MessageNode>(afterNodes.size)
        for (node in afterNodes) {
            afterById[node.id] = node
        }
        for (oldNode in beforeNodes) {
            val newNode = afterById[oldNode.id]
            if (newNode != null && oldNode.sameStoredContent(newNode)) continue
            diffSingleNode(oldNode, newNode, candidateAttachments, candidateArchives)
        }
    }

    if (candidateAttachments.isEmpty() && candidateArchives.isEmpty()) {
        return RemovedConversationReferences()
    }
    return RemovedConversationReferences(
        attachmentUrls = candidateAttachments,
        archiveIds = candidateArchives,
    ).excludingLive(current)
}

private fun diffSingleNode(
    oldNode: MessageNode,
    newNode: MessageNode?,
    candidateAttachments: MutableSet<String>,
    candidateArchives: MutableSet<String>,
) {
    val oldAttachments = LinkedHashSet<String>()
    val oldArchives = LinkedHashSet<String>()
    oldNode.collectReferences(oldAttachments, oldArchives)
    if (oldAttachments.isEmpty() && oldArchives.isEmpty()) return
    if (newNode != null) {
        val newAttachments = LinkedHashSet<String>()
        val newArchives = LinkedHashSet<String>()
        newNode.collectReferences(newAttachments, newArchives)
        oldAttachments.removeAll(newAttachments)
        oldArchives.removeAll(newArchives)
    }
    candidateAttachments.addAll(oldAttachments)
    candidateArchives.addAll(oldArchives)
}

internal fun Settings.referencedLocalFileUrls(): Set<String> = buildSet {
    fun addIfFileUrl(value: String?) {
        if (value?.startsWith("file://") == true) add(value)
    }
    addIfFileUrl((displaySetting.userAvatar as? Avatar.Image)?.url)
    addIfFileUrl(displaySetting.chatCustomFontPath)
    for (assistant in assistants) {
        addIfFileUrl((assistant.avatar as? Avatar.Image)?.url)
        addIfFileUrl(assistant.background)
        for (preset in assistant.presetMessages) {
            addAll(preset.parts.localFileUrls())
        }
    }
}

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

internal data class LiveArchiveState(
    val busy: Boolean = false,
    val referencedArchiveIds: Set<String> = emptySet(),
)

internal interface ReferenceCleanupEnvironment {
    val uploadsDir: File

    suspend fun settingsReferencedUrls(): Set<String>
    suspend fun hasDatabaseFileReference(url: String): Boolean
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
internal class PendingReferenceCleanupStore(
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
        mutex.withLock {
            ensureLoadedLocked()
            val convKey = conversationId.toString()
            val changed = recordCandidatesLocked(convKey, removed.attachmentUrls, validArchives, deleteConversation = false)
            val token = nextStageToken++
            inFlightCommits[token] = StagedCommit(
                conversationId = convKey,
                attachmentUrls = removed.attachmentUrls,
                archiveIds = validArchives,
                deleteConversation = false,
            )
            if (changed) writePayloadDurablyLocked()
            token
        }
    }

    suspend fun stageConversationDeletion(
        conversationId: Uuid,
        attachmentUrls: Set<String>,
        archiveIds: Set<String>,
    ): Long = withContext(Dispatchers.IO) {
        val validArchives = archiveIds.filterTo(LinkedHashSet(), ::isValidToolArchiveId)
        mutex.withLock {
            ensureLoadedLocked()
            val convKey = conversationId.toString()
            val changed = recordCandidatesLocked(convKey, attachmentUrls, validArchives, deleteConversation = true)
            val token = nextStageToken++
            inFlightCommits[token] = StagedCommit(
                conversationId = convKey,
                attachmentUrls = attachmentUrls,
                archiveIds = validArchives,
                deleteConversation = true,
            )
            if (changed) writePayloadDurablyLocked()
            token
        }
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
            attachmentRevisions.isNotEmpty() ||
                !archiveRevisions[key].isNullOrEmpty() ||
                key in deletedConversationRevisions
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
    ): Boolean = withContext(Dispatchers.IO) {
        val scopeKey = scopeConversationId?.toString()
        var deferredByInFlight = false
        val attachmentsToCheck: Map<String, Long>
        val archivesToCheck: Map<String, Map<String, Long>>
        val deletedConvsToCheck: Map<String, Long>

        mutex.withLock {
            try {
                ensureLoadedLocked()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logWarn("Cannot read pending cleanup journal: ${e.javaClass.simpleName}")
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
                for ((url, rev) in attachmentRevisions) {
                    if (url in inFlightUrls) deferredByInFlight = true else put(url, rev)
                }
            }
            archivesToCheck = LinkedHashMap<String, Map<String, Long>>().apply {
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
            deletedConvsToCheck = LinkedHashMap<String, Long>().apply {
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

        if (attachmentsToCheck.isNotEmpty()) {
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
                    val inDatabase = try {
                        env.hasDatabaseFileReference(url)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        allComplete = false
                        continue
                    }
                    if (inDatabase) {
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
    ): Boolean {
        if (attachmentUrls.isEmpty() && archiveIds.isEmpty() && !deleteConversation) return false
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
        return true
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
