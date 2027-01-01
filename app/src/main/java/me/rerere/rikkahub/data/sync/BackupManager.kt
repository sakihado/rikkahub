package me.rerere.rikkahub.data.sync

import android.content.Context
import me.rerere.rikkahub.data.files.AttachmentCopies
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.datastore.ConversationReferences
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsServiceLists
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.service.CHAT_DRAFTS_FILE
import me.rerere.rikkahub.service.ChatDraftManager
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.db.conversationReferences
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.MediaCreationFiles
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Shared archive format and restore lifecycle for local, WebDAV and S3 backups. */
class BackupManager(
    private val context: Context,
    private val database: AppDatabase,
    private val settingsStore: SettingsStore,
    private val json: Json,
    private val drafts: ChatDraftManager? = null,
    private val copies: AttachmentCopies = AttachmentCopies(),
) {
    private val restoreMutex = Mutex()

    suspend fun createBackup(includeDatabase: Boolean, includeFiles: Boolean): File = withContext(Dispatchers.IO) {
        if (includeFiles) copies.copying { writeBackup(includeDatabase, includeFiles) }
        else writeBackup(includeDatabase, includeFiles)
    }

    private suspend fun writeBackup(includeDatabase: Boolean, includeFiles: Boolean): File {
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        val archive = File.createTempFile("backup_${timestamp}_", ".zip", context.cacheDir)
        val staging = Files.createTempDirectory(context.cacheDir.toPath(), "backup-").toFile()
        return try {
            val settings = settingsStore.awaitLoaded()
            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("settings.json"))
                val settingsJson = json.encodeSettings(settings, settingsStore.launchCountFlow.first())
                zip.write(settingsJson.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                if (includeDatabase) {
                    val snapshot = File(staging, SQLiteConfiguration.DATABASE_NAME)
                    createDatabaseSnapshot(snapshot)
                    addFile(zip, snapshot, DatabaseBackup.ARCHIVE_DATABASE)
                    val draftFile = File(context.filesDir, CHAT_DRAFTS_FILE)
                    if (drafts != null) {
                        zip.putNextEntry(ZipEntry(CHAT_DRAFTS_FILE))
                        zip.write(drafts.backupSnapshot().toByteArray())
                        zip.closeEntry()
                    } else if (draftFile.isFile) addFile(zip, draftFile, CHAT_DRAFTS_FILE)
                }
                if (includeFiles) {
                    for (folder in ATTACHMENT_FOLDERS) {
                        val directory = File(context.filesDir, folder)
                        val files = if (folder in NESTED_ATTACHMENT_FOLDERS) {
                            directory.walkTopDown().asSequence()
                        } else {
                            directory.listFiles().orEmpty().asSequence()
                        }
                        for (file in files.filter { it.isFile }) {
                            currentCoroutineContext().ensureActive()
                            // A media result still being downloaded is incomplete and gets renamed when it finishes.
                            if (folder == FileFolders.MEDIA_CREATION &&
                                file.name.endsWith(MediaCreationFiles.PARTIAL_SUFFIX)
                            ) {
                                continue
                            }
                            val relative = file.relativeTo(directory).invariantSeparatorsPath
                            PendingRestore.resolveInside(directory, relative)
                            addFile(zip, file, "$folder/$relative")
                        }
                    }
                }
            }
            archive
        } catch (e: Throwable) {
            archive.delete()
            throw e
        } finally {
            staging.deleteRecursively()
        }
    }

    suspend fun stageRestore(archive: File, includeDatabase: Boolean, includeFiles: Boolean) =
        withContext(Dispatchers.IO) {
            restoreMutex.withLock {
                val restore = pendingRestore(context)
                val staging = restore.createStagingDirectory()
                try {
                    val payload = File(staging, "payload")
                    val stagedDatabase = File(payload, "database/${SQLiteConfiguration.DATABASE_NAME}")
                    val stagedWal = File(stagedDatabase.path + "-wal")
                    val seen = mutableSetOf<String>()
                    var restoredEntries = 0
                    ZipFile(archive).use { zip ->
                        for (entry in zip.entries()) {
                            currentCoroutineContext().ensureActive()
                            if (entry.isDirectory) continue
                            val target = when (entry.name) {
                                "settings.json" -> File(staging, "settings.json")
                                DatabaseBackup.ARCHIVE_DATABASE -> if (includeDatabase) stagedDatabase else null
                                CHAT_DRAFTS_FILE -> if (includeDatabase) File(payload, "files/$CHAT_DRAFTS_FILE") else null
                                DatabaseBackup.WAL -> if (includeDatabase) stagedWal else null
                                DatabaseBackup.SHM -> null // Rebuilt by SQLite; never restore shared-memory state.
                                else -> if (includeFiles && isAttachment(entry.name)) {
                                    PendingRestore.resolveInside(File(payload, "files"), entry.name)
                                } else {
                                    null
                                }
                            } ?: continue
                            require(seen.add(entry.name)) { "Duplicate backup entry: ${entry.name}" }
                            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) {
                                "Cannot create backup staging directory"
                            }
                            zip.getInputStream(entry).use { input ->
                                FileOutputStream(target).use { output ->
                                    input.copyTo(output)
                                    output.fd.sync()
                                }
                            }
                            restoredEntries++
                        }
                    }
                    require(restoredEntries > 0) { "No selected data found in the backup" }
                    require(!File(payload, "files/$CHAT_DRAFTS_FILE").exists() || stagedDatabase.exists()) { "Drafts require the corresponding database" }
                    require(!stagedWal.exists() || stagedDatabase.exists()) { "Backup WAL has no matching database" }
                    if (stagedDatabase.exists()) {
                        context.validateHistoryCopy(stagedDatabase, File(payload, "files"))
                    }

                    val references = context.conversationReferences(stagedDatabase.takeIf { it.isFile })
                    stageSettings(staging, json, references)
                    currentCoroutineContext().ensureActive()
                    restore.publish(staging)
                } finally {
                    staging.deleteRecursively()
                }
            }
        }

    private fun createDatabaseSnapshot(destination: File) {
        try {
            DatabaseBackup.createSnapshot(database.openHelper.writableDatabase, destination)
        } catch (e: Exception) {
            // 迁移失败、降级安装时 Room 打不开库，应用一碰数据库就崩，只能进安全模式导出。
            // 迁移在事务里，失败会回滚，盘上还是迁移前的完整数据，直接从文件拍快照
            Log.w(TAG, "Room snapshot failed, falling back to the database file", e)
            check(!destination.exists() || destination.delete()) { "Cannot remove partial snapshot" }
            try {
                DatabaseBackup.createFileSnapshot(
                    context,
                    context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
                    destination
                )
            } catch (fallback: Exception) {
                e.addSuppressed(fallback)
                throw e
            }
        }
    }

    private fun isAttachment(name: String): Boolean {
        val folder = name.substringBefore('/')
        if (folder !in ATTACHMENT_FOLDERS || '/' !in name) return false
        val relative = name.substringAfter('/')
        require(relative.isNotBlank()) { "Invalid backup attachment: $name" }
        require(folder in NESTED_ATTACHMENT_FOLDERS || '/' !in relative) { "Invalid backup attachment: $name" }
        return true
    }

    private fun addFile(zip: ZipOutputStream, file: File, name: String) {
        zip.putNextEntry(ZipEntry(name))
        file.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }

    companion object {
        private const val TAG = "BackupManager"

        private val ATTACHMENT_FOLDERS =
            listOf(FileFolders.UPLOAD, FileFolders.SKILLS, FileFolders.FONTS, FileFolders.MEDIA_CREATION, ToolOutputStore.DIRECTORY)

        /** Backed up with their subdirectories; the other folders only contain top-level files. */
        private val NESTED_ATTACHMENT_FOLDERS = setOf(FileFolders.SKILLS, FileFolders.MEDIA_CREATION, ToolOutputStore.DIRECTORY)

        // 启动次数不在 Settings 里，备份文件里仍放在 settings.json 的这个字段，和旧备份保持一致
        private const val LAUNCH_COUNT_KEY = "launchCount"

        private fun Json.encodeSettings(settings: Settings, launchCount: Int): String {
            val fields = encodeToJsonElement(settings).jsonObject + (LAUNCH_COUNT_KEY to JsonPrimitive(launchCount))
            return encodeToString(JsonObject(fields))
        }

        // 更早的备份没有这个字段，按 0 恢复，和它还在 Settings 里时的默认值一致
        private fun JsonObject.launchCount(): Int = get(LAUNCH_COUNT_KEY)?.let {
            (it as? JsonPrimitive)?.intOrNull ?: throw IllegalArgumentException("备份启动次数无效")
        } ?: 0

        internal fun stageSettings(
            staging: File,
            json: Json,
            references: ConversationReferences = ConversationReferences.Unavailable,
        ) {
            val settingsFile = File(staging, "settings.json")
            if (!settingsFile.exists()) return
            val source = settingsFile.readText()
            val root = json.parseToJsonElement(SettingsJsonMigrator.migrate(source)).jsonObject
            // An empty/unrelated object would otherwise decode as a complete factory reset.
            require(Settings.serializer().descriptor.elementNames.any { it in root }) { "未找到可识别的备份配置" }
            val launchCount = root.launchCount()
            val lists = SettingsServiceLists(json)
            val base = try {
                val other = root - "searchServices" - "mcpServers" - "assistants" - "providers"
                json.decodeFromJsonElement<Settings>(JsonObject(other))
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("无法读取备份配置")
            }
            val decoded = base.copy(
                assistants = root["assistants"]?.let(lists::assistants) ?: base.assistants,
                providers = root["providers"]?.let(lists::providers) ?: base.providers,
                searchServices = root["searchServices"]?.let(lists::search) ?: base.searchServices,
                mcpServers = root["mcpServers"]?.let(lists::mcp) ?: base.mcpServers,
            )
            var partial = false
            val settings = lists.finish(decoded, references) { isolated ->
                // V1–V5 change entries, not their positions. Rescue the pre-migration values.
                val original = isolated.originalEntries(json.parseToJsonElement(source).jsonObject)
                PendingRestore.writeDurably(File(staging, PendingRestore.ISOLATED_SERVICES), json.encodeToString(original))
                partial = true
            }
            require(!settings.init) { "Backup contains uninitialized settings" }
            // Persist the migrated value once, including generated IDs, for restart/retry consistency.
            PendingRestore.writeDurably(settingsFile, json.encodeSettings(settings, launchCount))
            if (partial) PendingRestore.sealPartialRestore(staging)
        }

        private fun pendingRestore(context: Context) = PendingRestore(
            root = File(context.noBackupFilesDir, "backup-restore"),
            databaseFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
            filesDir = context.filesDir,
        )

        /** Must finish before Koin, Room, SettingsStore or any background consumers are initialized. */
        suspend fun applyPendingRestore(
            context: Context,
            json: Json,
            onIsolation: (String) -> Unit = {},
        ): Boolean = withContext(Dispatchers.IO) {
            pendingRestore(context).apply(
                onIsolation, context.conversationReferences(),
                validatePayload = { copy, files -> context.validateHistoryCopy(copy, files) },
                prepareConversations = { replacing ->
                    if (replacing) {
                        // A pre-upgrade journal can already have moved a v1 file. Roll back that
                        // whole batch, rather than committing settings before validating the DB.
                        val installed = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME)
                        check(SQLiteConfiguration.openReadOnly(context, installed).use { it.version } == 43)
                    } else context.upgradeHistory()
                    SettingsStore.prepareConversationRestore(context, replacing)
                },
            ) { settingsJson ->
                SettingsStore.restoreBeforeInitialization(
                    context = context,
                    settings = json.decodeFromString<Settings>(settingsJson),
                    launchCount = json.parseToJsonElement(settingsJson).jsonObject.launchCount(),
                )
            }
        }
    }
}
