package me.rerere.rikkahub.data.sync

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.ConversationReferences
import me.rerere.rikkahub.data.datastore.IsolatedServices
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.checkBindings
import me.rerere.rikkahub.data.datastore.settingsDigest
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import me.rerere.rikkahub.service.CHAT_DRAFTS_FILE
import me.rerere.rikkahub.service.stageChatDrafts
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/**
 * Staged restores live outside cache and are installed before any database/settings consumers start.
 * The journal and atomic moves allow an interrupted installation to resume on the next launch.
 */
internal class PendingRestore(
    private val root: File,
    private val databaseFile: File,
    private val filesDir: File,
) {
    private val pending get() = File(root, "pending")

    fun createStagingDirectory(): File {
        check(!pending.exists()) { "A backup restore is already pending. Restart the app first." }
        check(root.isDirectory || root.mkdirs()) { "Cannot create backup staging directory" }
        return Files.createTempDirectory(root.toPath(), "preparing-").toFile()
    }

    fun publish(staging: File) {
        check(!pending.exists()) { "A backup restore is already pending. Restart the app first." }
        move(staging, pending)
    }

    suspend fun apply(
        onIsolation: (String) -> Unit = {},
        references: ConversationReferences = ConversationReferences.Unavailable,
        prepareConversations: suspend (replacingDatabase: Boolean) -> Unit = {},
        validatePayload: suspend (database: File, files: File) -> Unit = { _, _ -> },
        restoreSettings: suspend (String) -> Unit,
    ): Boolean {
        // Completed restores must never be replayed, even if cleanup was interrupted.
        root.listFiles()?.filter {
            it.name.startsWith("completed-") || it.name.startsWith("preparing-")
        }?.forEach { it.deleteRecursively() }
        if (!pending.isDirectory) return false

        val journal = File(pending, "journal.json")
        val entries = if (journal.exists()) {
            // An existing journal may describe an interrupted installation; keep it if reading fails.
            Json.decodeFromString<List<RestoreEntry>>(journal.readText())
        } else {
            try {
                // An older binary may have queued the restore. Recheck the actual copy and the
                // final local file namespace before merging drafts or moving even one live file.
                val database = File(pending, "payload/database/${databaseFile.name}")
                if (database.isFile) validatePayload(database, File(pending, "payload/files"))
                buildEntries().also { writeDurably(journal, Json.encodeToString(it)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No live files have been changed yet, so this restore can be safely rejected.
                move(pending, File(root, "failed-${UUID.randomUUID()}"))
                throw RestoreFailedException(e)
            }
        }
        var rejected: IsolatedServices? = null
        try {
            // Save only the rejected entries outside pending before installing any settings.
            // Kept in noBackupFilesDir, replaced by the next partial import, never exported.
            val isolated = File(pending, ISOLATED_SERVICES)
            val settings = File(pending, "settings.json")
            val receipt = File(pending, ISOLATION_RECEIPT)
            if (!Files.notExists(receipt.toPath(), NOFOLLOW_LINKS)) {
                check(receipt.readText() == isolationReceipt(settings, isolated)) { "Incomplete partial restore" }
            }
            if (!Files.notExists(isolated.toPath(), NOFOLLOW_LINKS)) {
                val raw = isolated.readText()
                rejected = Json.decodeFromString<IsolatedServices>(raw)
                writeDurably(File(root, ISOLATED_SERVICES), raw)
            }
            entries.forEach { entry ->
                val target = targetFile(entry.path)
                val original = File(pending, "originals/${entry.path}")
                val source = File(pending, "payload/${entry.path}")
                if (entry.install && !source.exists()) {
                    // A previous process already moved this source into place.
                    check(target.isFile) { "Interrupted restore is missing ${entry.path}" }
                } else {
                    if (entry.hadOriginal && !original.exists()) move(target, original)
                    if (entry.install) move(source, target)
                }
            }
            // Also handles database-only imports and journals written before this upgrade.
            val replacingDatabase = entries.any { it.install && it.path == "database/${databaseFile.name}" }
            if (replacingDatabase || settings.isFile) prepareConversations(replacingDatabase)
            if (settings.isFile) {
                val raw = settings.readText()
                // The live DB can change between staging and restart. Check the final installed DB
                // before writing Settings, while the file journal can still roll back all moves.
                if (rejected != null && (rejected.assistants.isNotEmpty() || rejected.providers.isNotEmpty())) {
                    rejected.checkBindings(JsonInstant.decodeFromString<Settings>(raw), references)
                }
                restoreSettings(raw)
            }
        } catch (e: CancellationException) {
            // Like process interruption: retain the journal and retry the same staged IDs.
            throw e
        } catch (e: Exception) {
            try {
                rollback(entries)
            } catch (rollbackError: Exception) {
                e.addSuppressed(rollbackError)
                // Do not start the app with a partially restored database. Keep the journal for retry.
                throw e
            }
            move(pending, File(root, "failed-${UUID.randomUUID()}"))
            throw RestoreFailedException(e)
        }

        // Commit by removing the pending name atomically before any live connection can be opened.
        // If this move fails, startup aborts and the next launch retries the same installation.
        val completed = File(root, "completed-${UUID.randomUUID()}")
        move(pending, completed)
        completed.deleteRecursively()
        rejected?.notice()?.let(onIsolation)
        return true
    }

    private fun buildEntries(): List<RestoreEntry> {
        val payload = File(pending, "payload")
        // Merge once, at restart, before the journal records any moves. Resumption uses the same bytes.
        stageChatDrafts(File(payload, "files/$CHAT_DRAFTS_FILE"), File(filesDir, CHAT_DRAFTS_FILE))
        val paths = payload.walkTopDown().filter { it.isFile }.map {
            it.relativeTo(payload).invariantSeparatorsPath
        }.toList().sorted()
        val entries = paths.map { path ->
            RestoreEntry(path, install = true, hadOriginal = targetFile(path).exists())
        }.toMutableList()
        if (paths.contains("database/${databaseFile.name}")) {
            // The new database is standalone. Keep the old DB's sidecars with the old DB only.
            for (suffix in listOf("-wal", "-shm", "-journal")) {
                val path = "database/${databaseFile.name}$suffix"
                entries.add(0, RestoreEntry(path, install = false, hadOriginal = targetFile(path).exists()))
            }
        }
        return entries
    }

    private fun rollback(entries: List<RestoreEntry>) {
        entries.asReversed().forEach { entry ->
            val target = targetFile(entry.path)
            val original = File(pending, "originals/${entry.path}")
            val source = File(pending, "payload/${entry.path}")
            if (entry.install && !source.exists() && target.exists()) move(target, source)
            if (original.exists()) move(original, target)
        }
    }

    private fun targetFile(path: String): File {
        return when {
            path.startsWith("database/") -> {
                val name = path.removePrefix("database/")
                require(name in listOf(
                    databaseFile.name, databaseFile.name + "-wal",
                    databaseFile.name + "-shm", databaseFile.name + "-journal"
                )) {
                    "Invalid restore database path"
                }
                File(databaseFile.parentFile, name)
            }
            path.startsWith("files/") -> resolveInside(filesDir, path.removePrefix("files/"))
            else -> error("Invalid restore path: $path")
        }
    }

    @Serializable
    private data class RestoreEntry(val path: String, val install: Boolean, val hadOriginal: Boolean)

    companion object {
        const val ISOLATED_SERVICES = "isolated-services.json"
        private const val ISOLATION_RECEIPT = "isolation.sha256"

        // Internal staging only. The rescue file is also required for the startup binding check.
        fun sealPartialRestore(staging: File) {
            val isolated = File(staging, ISOLATED_SERVICES)
            writeDurably(File(staging, ISOLATION_RECEIPT), isolationReceipt(File(staging, "settings.json"), isolated))
        }

        private fun isolationReceipt(settings: File, isolated: File) =
            "${settings.settingsDigest()}:${isolated.settingsDigest()}"

        fun resolveInside(root: File, relativePath: String): File {
            require(relativePath.isNotBlank() && !relativePath.startsWith('/') &&
                '\\' !in relativePath && relativePath.split('/').none { it == ".." || it == "." }) {
                "Invalid backup file path: $relativePath"
            }
            val target = File(root, relativePath).canonicalFile
            require(target.path.startsWith(root.canonicalPath + File.separator)) {
                "Backup file is outside its target directory"
            }
            return target
        }

        fun writeDurably(file: File, text: String) {
            val temporary = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(temporary).use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            move(temporary, file)
        }

        private fun move(source: File, target: File) {
            val parent = requireNotNull(target.parentFile)
            check(parent.isDirectory || parent.mkdirs()) { "Cannot create restore directory" }
            Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
    }
}

/** Only thrown when original files are intact and the failed import has been isolated. */
internal class RestoreFailedException(cause: Exception) : Exception("Backup restore failed; original files restored", cause)
