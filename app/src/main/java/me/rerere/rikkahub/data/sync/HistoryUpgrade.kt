package me.rerere.rikkahub.data.sync

import android.content.Context
import android.net.Uri
import me.rerere.rikkahub.service.relocateDraftAttachments
import me.rerere.rikkahub.service.resolveLocalFileFromUrl
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.withTransaction
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.archive
import me.rerere.rikkahub.data.datastore.SETTINGS_STORE_NAME
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.db.migrations.verifyHistory
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.model.forEachStoredParts
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.service.CHAT_DRAFTS_FILE
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

/** Run before settings or sessions open the live DB. No parallel writers at this point. */
internal suspend fun Context.upgradeHistory() {
    val live = getDatabasePath(SQLiteConfiguration.DATABASE_NAME)
    val root = File(noBackupFilesDir, "history-upgrade")
    val restore = PendingRestore(root, live, filesDir)
    // A crash between two renames can leave no live file. Always replay the journal first.
    suspend fun install() = restore.apply(
        validatePayload = { copy, _ -> validateHistoryCopy(copy) },
    ) { error("Unexpected settings in database upgrade") }
    if (install()) return
    if (Files.notExists(live.toPath(), NOFOLLOW_LINKS)) return
    check(live.length() > 0) { "Empty source database" }
    val version = SQLiteConfiguration.openReadOnly(this, live).use { it.version }
    check(version in 1..43) { "Unsupported source database" }
    // 42 already has original history. Room only adds the empty queue table in place.
    if (version >= 42) return

    val staging = restore.createStagingDirectory()
    try {
        val rescue = File(staging, "source").apply { check(mkdir()) }
        val snapshot = File(rescue, live.name)
        DatabaseBackup.createFileSnapshot(this, live, snapshot)
        val settings = preferencesDataStoreFile(SETTINGS_STORE_NAME)
        for (file in listOf(settings, File(filesDir, CHAT_DRAFTS_FILE), File(filesDir, FileFolders.UPLOAD),
            File(filesDir, ToolOutputStore.DIRECTORY))) {
            if (!Files.notExists(file.toPath(), NOFOLLOW_LINKS)) {
                check(file.copyRecursively(File(rescue, file.name)))
            }
        }
        val copy = File(staging, "payload/database/${live.name}")
        snapshot.copyTo(copy)
        // Keep the complete pre-switch batch past the journal. The first launch validates
        // before publishing; after interruption validate again before making the moves.
        validateHistoryCopy(copy)
        Files.move(rescue.toPath(), File(root, "v1-${staging.name}").toPath(), ATOMIC_MOVE)
        restore.publish(staging)
    } finally {
        staging.deleteRecursively()
    }
    check(restore.apply { error("Unexpected settings in database upgrade") })
}

/** A restore cannot borrow an unrelated local archive or attachment omitted from the ZIP. */
internal suspend fun Context.validateHistoryCopy(copy: File, incoming: File? = null) {
    DatabaseBackup.normalize(this, copy)
    // Room can initialize an empty, valid SQLite file. An incoming database must be an existing product schema.
    SQLiteConfiguration.openReadOnly(this, copy).use { db ->
        check(db.version > 0 && db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND lower(name)='conversationentity'").use {
            it.moveToFirst()
        }) { "Unrecognized backup database" }
    }
    fun relocate(url: String): String {
        val source = resolveLocalFileFromUrl(url) ?: error("Invalid attachment URL")
        if (source.parentFile?.name != FileFolders.UPLOAD || source.parentFile?.parentFile?.name != "files") {
            check(incoming == null) { "Backup references a file outside managed uploads" }
            return url
        }
        val path = "${FileFolders.UPLOAD}/${source.name}"
        if (incoming != null) checkSupplied(incoming, path)
        // /data/user/0 and /data/data can denote the same directory. Validate the canonical
        // location, but mint URLs in the same namespace as FilesManager and reference cleanup.
        val local = File(filesDir, path)
        check(local.canonicalFile == PendingRestore.resolveInside(filesDir, path))
        return if (source.canonicalFile == local.canonicalFile) url else Uri.fromFile(local).toString()
    }
    if (incoming != null) relocateDraftAttachments(incoming.resolve(CHAT_DRAFTS_FILE), ::relocate)
    val room = AppDatabaseFactory.staged(this, copy, ::relocate)
    try {
        room.withTransaction {
            val db = room.openHelper.writableDatabase
            if (incoming != null) {
                db.query("SELECT payload, item_id FROM conversation_queue").use { rows ->
                    while (rows.moveToNext()) {
                        val saved = JsonInstant.decodeFromString<QueuedInput>(rows.getString(0))
                        check(saved.id.toString() == rows.getString(1)) { "Invalid queued identity" }
                        for (url in saved.parts.localFileUrls()) check(relocate(url) == url) {
                            "Queued attachment belongs to a different install path"
                        }
                    }
                }
            }
            db.verifyHistory { id, nodes ->
                if (incoming != null) for (node in nodes) node.forEachStoredParts { parts ->
                    for (url in parts.localFileUrls()) {
                        // V2 references are immutable. Do not silently change an identity-bound input.
                        check(relocate(url) == url) { "Backup attachment belongs to a different install path" }
                    }
                    for (part in parts.filterIsInstance<UIMessagePart.Tool>()) {
                        val archive = part.archive() ?: continue
                        checkSupplied(incoming, "${ToolOutputStore.DIRECTORY}/$id/${archive.archiveId}.txt")
                    }
                }
            }
        }
        DatabaseBackup.checkpoint(room.openHelper.writableDatabase)
    } finally {
        room.close()
    }
    DatabaseBackup.removeSidecars(copy)
}

private fun Context.checkSupplied(incoming: File, path: String) {
    check(PendingRestore.resolveInside(incoming, path).isFile ||
        Files.notExists(PendingRestore.resolveInside(filesDir, path).toPath(), NOFOLLOW_LINKS)) {
        "Missing backup file conflicts with a local file; restore with matching attachments"
    }
}
