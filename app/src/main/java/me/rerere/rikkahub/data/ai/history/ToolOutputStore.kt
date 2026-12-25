package me.rerere.rikkahub.data.ai.history

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.ToolOutputArchiveMetadata
import me.rerere.ai.ui.toMetadata
import java.io.File
import java.io.IOException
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
        limit: Int = 8_000,
    ): String = withArchive(conversationId, archiveId) {
        page(offset.coerceAtLeast(0), limit.coerceIn(1, MAX_READ_CHARS)).content
    }

    /** The reader resolves a visible metadata record first. Never interpret a ref or a tool path as a file. */
    internal suspend fun <T> withArchive(
        conversationId: Uuid,
        archiveId: String,
        expectedBytes: Long? = null,
        prefix: String = "",
        block: suspend HistoryText.() -> T,
    ): T = withContext(Dispatchers.IO) {
        if (!isValidArchiveId(archiveId)) throw IOException("Invalid archive id")
        val file = archiveFile(conversationId.toString(), archiveId)
        if (!file.isFile || expectedBytes != null && expectedBytes != file.length()) {
            throw IOException("Tool output archive is missing or damaged")
        }
        file.bufferedReader().use { HistoryText(prefix, it).block() }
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
        internal fun inDirectory(root: File) = ToolOutputStore(root)
        internal fun isValidArchiveId(value: String): Boolean =
            value.isNotBlank() && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }
    }
}

data class ToolOutputArchive(
    val archiveId: String,
    val totalChars: Int,
    val totalBytes: Long,
    val metadata: kotlinx.serialization.json.JsonObject,
)
