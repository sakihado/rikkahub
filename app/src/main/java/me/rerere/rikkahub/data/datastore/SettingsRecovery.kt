package me.rerere.rikkahub.data.datastore

import android.content.Context
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.data.db.conversationReferences
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** Only prepare() touches the live path, before opening the process DataStore. */
internal class SettingsRecovery(
    private val live: File,
    private val root: File,
    private val references: ConversationReferences = ConversationReferences.Unavailable,
) {
    constructor(context: Context) : this(
        context.preferencesDataStoreFile(SETTINGS_STORE_NAME),
        File(context.noBackupFilesDir, "settings-snapshots"),
        context.conversationReferences(),
    )

    private fun pending() = checkNotNull(root.listFiles()).filter { it.extension == "pending" }.also {
        check(it.size <= 1)
    }.singleOrNull()

    fun snapshots(): List<File> = checkNotNull(root.listFiles())
        .filter { it.extension == "raw" && it.isFile && it.length() > 0 }
        .sortedByDescending { it.lastModified() }

    suspend fun open(restore: suspend () -> Unit, create: () -> SettingsStore): SettingsStore {
        prepare()
        restore()
        return create().also { it.awaitLoaded() }
    }

    fun prepare() {
        Files.createDirectories(root.toPath())
        root.listFiles()?.filter { it.name.startsWith("work-") }?.forEach { it.deleteRecursively() }
        // exists() also returns false on access errors. Only a definite absence means first launch.
        val original = if (Files.notExists(live.toPath(), NOFOLLOW_LINKS)) null else snapshot()
        val candidate = pending()
        if (candidate == null) {
            check(original == null || original.length() > 0) { "Empty settings file" }
            return
        }
        if (candidate.settingsDigest() != candidate.nameWithoutExtension) {
            Files.delete(candidate.toPath())
            error("Damaged settings recovery candidate")
        }
        Files.createDirectories(requireNotNull(live.parentFile).toPath())
        // The rename consumes the pending request: a crash leaves either a retry or a complete install.
        Files.move(candidate.toPath(), live.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    internal fun snapshot(): File {
        val attributes = Files.readAttributes(live.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(attributes.isRegularFile && attributes.size() <= MAX_BYTES)
        val hash = live.settingsDigest()
        val target = File(root, "$hash.raw")
        if (target.isFile && target.settingsDigest() == hash) return target
        val tmp = File.createTempFile("work-", ".tmp", root)
        try {
            live.inputStream().use { input ->
                FileOutputStream(tmp).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            check(tmp.length() == attributes.size() && tmp.settingsDigest() == hash)
            Files.move(tmp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            snapshots().filterNot { it == target }.drop(3).forEach { Files.delete(it.toPath()) }
            return target
        } finally {
            tmp.delete()
        }
    }

    /** null means a separately confirmed reset. Never open a second store on the live file. */
    suspend fun stage(source: File?) {
        val work = Files.createTempDirectory(root.toPath(), "work-").toFile()
        try {
            val candidate = File(work, "candidate.preferences_pb")
            if (source != null) {
                require(source in snapshots() && source.length() in 1L..MAX_BYTES)
                source.copyTo(candidate)
                check(candidate.settingsDigest() == source.nameWithoutExtension)
            }
            val job = SupervisorJob()
            try {
                val disk = createSettingsDataStore(candidate, CoroutineScope(job + Dispatchers.IO), references)
                disk.data.first().validatedSettings(references)
            } finally {
                job.cancelAndJoin()
            }
            check(candidate.length() in 1L..MAX_BYTES)
            FileOutputStream(candidate, true).use { it.fd.sync() }
            val target = File(root, "${candidate.settingsDigest()}.pending")
            // Separate activity instances can issue competing confirmations.
            synchronized(SettingsRecovery::class) {
                check(pending() == null)
                Files.move(candidate.toPath(), target.toPath(), ATOMIC_MOVE)
            }
        } finally {
            work.deleteRecursively()
        }
    }

    private companion object {
        const val MAX_BYTES = 64L * 1024 * 1024
    }
}

internal fun File.settingsDigest(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().toHexString()
}
