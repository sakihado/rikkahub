package me.rerere.rikkahub.data.ai.history

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.ToolOutputArchiveMetadata
import me.rerere.ai.ui.toMetadata
import java.io.File
import kotlin.uuid.Uuid

/** A durable, conversation-scoped archive for large tool outputs. */
class ToolOutputStore private constructor(
    private val root: File,
) {
    constructor(context: Context) : this(
        // Do not expose durable archives through the shared /tool_outputs workspace mount.
        File(context.filesDir, DIRECTORY)
    )

    init {
        root.mkdirs()
    }

    suspend fun write(
        conversationId: Uuid,
        content: String,
    ): ToolOutputArchive = withContext(Dispatchers.IO) {
        val archiveId = Uuid.random().toString()
        val directory = conversationDirectory(conversationId.toString()).apply { mkdirs() }
        val file = File(directory, "$archiveId.txt")
        file.writeText(content)
        ToolOutputArchive(
            archiveId = archiveId,
            totalChars = content.length,
            totalBytes = file.length(),
            metadata = ToolOutputArchiveMetadata(
                archiveId = archiveId,
                totalChars = content.length,
                totalBytes = file.length(),
            ).toMetadata(),
        )
    }

    suspend fun read(
        conversationId: Uuid,
        archiveId: String,
        offset: Int = 0,
        limit: Int = DEFAULT_READ_LIMIT,
    ): String = withContext(Dispatchers.IO) {
        readCharacterRange(archiveFile(conversationId.toString(), archiveId), offset, limit)
    }

    /** Only open archives referenced by the active branch. Never resolve paths from tool text. */
    suspend fun search(
        conversationId: Uuid,
        archiveId: String,
        query: String,
    ): ToolOutputSearchHit? = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext null
        val file = archiveFile(conversationId.toString(), archiveId)
        if (!file.isFile) return@withContext null
        file.bufferedReader().use { reader ->
            val buffer = CharArray(16_384)
            var overlap = ""
            var offset = 0
            while (true) {
                ensureActive()
                val count = reader.read(buffer)
                if (count <= 0) break
                val chunk = overlap + String(buffer, 0, count)
                val index = chunk.indexOf(query, ignoreCase = true)
                if (index >= 0) {
                    val start = (index - SNIPPET_RADIUS).coerceAtLeast(0)
                    val end = (index + query.length + SNIPPET_RADIUS).coerceAtMost(chunk.length)
                    return@withContext ToolOutputSearchHit(offset - overlap.length + start, chunk.substring(start, end))
                }
                offset += count
                overlap = chunk.takeLast(query.length + SNIPPET_RADIUS)
            }
        }
        null
    }

    /** Keep refs stable, but make the fork independent of the source conversation's lifetime. */
    suspend fun copyReferenced(source: Uuid, destination: Uuid, archiveIds: Set<String>) = withContext(Dispatchers.IO) {
        require(source != destination)
        for (id in archiveIds) {
            ensureActive()
            val file = archiveFile(source.toString(), id)
            if (file.isFile) file.copyTo(archiveFile(destination.toString(), id))
        }
    }

    suspend fun deleteConversation(conversationId: Uuid): Boolean = withContext(Dispatchers.IO) {
        val dir = conversationDirectory(conversationId.toString())
        !dir.exists() || (dir.deleteRecursively() && !dir.exists())
    }

    /** Delete specific archive files owned by [conversationId]. Returns true only when none remain on disk. */
    suspend fun deleteArchives(conversationId: Uuid, archiveIds: Set<String>): Boolean = withContext(Dispatchers.IO) {
        if (archiveIds.isEmpty()) return@withContext true
        val dirId = conversationId.toString()
        if (!isSafeSegment(dirId)) return@withContext true
        var allDeleted = true
        for (archiveId in archiveIds) {
            ensureActive()
            if (!isSafeSegment(archiveId)) continue
            val file = archiveFile(dirId, archiveId)
            if (file.exists() && (!file.delete() || file.exists())) {
                allDeleted = false
            }
        }
        val dir = conversationDirectory(dirId)
        if (dir.isDirectory && dir.list()?.isEmpty() == true) {
            dir.delete()
        }
        allDeleted
    }

    /** Returns safe archive IDs currently stored on disk for [conversationId], or null if the directory could not be listed. */
    suspend fun listArchiveIds(conversationId: Uuid): Set<String>? = withContext(Dispatchers.IO) {
        val dir = conversationDirectory(conversationId.toString())
        if (!dir.exists()) return@withContext emptySet()
        val entries = dir.listFiles() ?: return@withContext null
        entries.asSequence()
            .filter { it.isFile && it.name.endsWith(".txt") }
            .map { it.name.removeSuffix(".txt") }
            .filter(::isSafeSegment)
            .toSet()
    }

    private fun readCharacterRange(file: File, offset: Int, limit: Int): String {
        require(file.isFile) { "tool output archive not found" }
        val start = offset.coerceAtLeast(0)
        val buffer = CharArray(limit.coerceIn(1, MAX_READ_LIMIT))
        return file.bufferedReader().use { reader ->
            var skipped = 0L
            while (skipped < start) {
                val count = reader.skip((start - skipped).toLong())
                if (count <= 0L) return@use ""
                skipped += count
            }
            var length = 0
            while (length < buffer.size) {
                val count = reader.read(buffer, length, buffer.size - length)
                if (count <= 0) break
                length += count
            }
            if (length <= 0) "" else String(buffer, 0, length)
        }
    }

    private fun conversationDirectory(conversationId: String): File {
        require(isSafeSegment(conversationId)) { "Invalid conversation id" }
        return File(root, conversationId)
    }

    private fun archiveFile(conversationId: String, archiveId: String): File {
        require(isSafeSegment(archiveId)) { "Invalid archive id" }
        return File(conversationDirectory(conversationId), "$archiveId.txt")
    }

    private fun isSafeSegment(value: String): Boolean =
        value.isNotBlank() && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    companion object {
        internal const val DIRECTORY = "conversation_tool_archives"
        private const val DEFAULT_READ_LIMIT = 8_000
        private const val MAX_READ_LIMIT = 16_000
        internal fun inDirectory(root: File) = ToolOutputStore(root)
        internal fun isValidArchiveId(value: String): Boolean =
            value.isNotBlank() && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }

        private const val SNIPPET_RADIUS = 240
    }
}

data class ToolOutputArchive(
    val archiveId: String,
    val totalChars: Int,
    val totalBytes: Long,
    val metadata: kotlinx.serialization.json.JsonObject,
)

data class ToolOutputSearchHit(
    val offset: Int,
    val snippet: String,
)
