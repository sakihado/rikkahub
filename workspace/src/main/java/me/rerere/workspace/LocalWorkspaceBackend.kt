package me.rerere.workspace

import android.os.Build
import androidx.annotation.Keep
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFileAttributeView
import java.util.UUID

/** 本机上的工作区: 文件落在 [WorkspaceManager] 管理的目录下, 命令在 PRoot Rootfs 内执行 */
class LocalWorkspaceBackend(
    private val manager: WorkspaceManager,
    private val root: String,
    private val shellCompatibilityMode: Boolean = false,
    private val hostAccess: Boolean = false,
    /** 该工作区自己的挂载, 叠加在 [WorkspaceManager] 的全局挂载表之后 */
    private val extraMounts: List<WorkspaceBindMount> = emptyList(),
) : WorkspaceBackend {
    override val layout: WorkspaceLayout = manager.layout(hostAccess = hostAccess, extraMounts = extraMounts)

    override fun shell(): String = manager.rootfsShell(root)

    override fun listFiles(area: WorkspaceStorageArea, path: String): List<WorkspaceFileEntry> {
        manager.ensureWorkspace(root)
        return manager.listFiles(root, path, area)
    }

    override fun readText(path: String): String {
        manager.ensureWorkspace(root)
        return manager.readText(root, path)
    }

    override fun writeText(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry {
        manager.ensureWorkspace(root)
        return manager.writeText(root, path, text, overwrite)
    }

    override fun importFile(
        area: WorkspaceStorageArea,
        destinationPath: String,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        manager.ensureWorkspace(root)
        return manager.importFile(root, destinationPath, area, fileName, inputStream)
    }

    override fun createDirectory(area: WorkspaceStorageArea, path: String): WorkspaceFileEntry {
        manager.ensureWorkspace(root)
        return manager.createDirectory(root, path, area)
    }

    override fun fileSize(area: WorkspaceStorageArea, path: String): Long =
        manager.fileSize(root, path, area)

    override fun exportFile(area: WorkspaceStorageArea, path: String, outputStream: OutputStream) =
        manager.exportFile(root, path, area, outputStream)

    override fun deleteFile(area: WorkspaceStorageArea, path: String, recursive: Boolean): Boolean =
        manager.deleteFile(root, path, recursive, area)

    override fun absoluteFileSize(path: String): Long {
        manager.ensureWorkspace(root)
        return manager.rootfsFileSize(root, path, hostAccess = hostAccess, extraMounts = extraMounts)
    }

    override fun exportAbsoluteFile(path: String, outputStream: OutputStream) {
        manager.ensureWorkspace(root)
        manager.exportRootfsFile(root, path, outputStream, hostAccess = hostAccess, extraMounts = extraMounts)
    }

    override fun writeAbsoluteText(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry {
        val normalized = layout.normalizeAbsolutePath(path)
            ?: throw IllegalArgumentException("Path must be an absolute path inside Rootfs: $path")
        require(!layout.isReadOnly(normalized)) {
            "Path is mounted read-only: $path. Write inside /workspace instead, or use workspace_export_file to export artifacts to Download/RikkaHub."
        }
        require(layout.normalizeToolPath(path) != null) { "Path is outside the accessible workspace mounts: $path" }
        writeWorkspaceFile(normalized, text, overwrite)?.let { return it }

        // Absolute symlink targets and non-files-area mounts must be resolved inside PRoot.
        val pathArg = normalized.shellQuote()
        val result = runCommand(
            action = "Write file",
            command = """
                if [ -e $pathArg ] && [ ${if (overwrite) 0 else 1} = 1 ]; then
                  printf '%s\n' ${"File already exists: $path".shellQuote()} >&2
                  exit 1
                fi
                if [ -e $pathArg ] && [ ! -f $pathArg ]; then
                  printf '%s\n' ${"Path is not a file: $path".shellQuote()} >&2
                  exit 1
                fi
                parent=${'$'}(dirname -- $pathArg) || exit 1
                mkdir -p -- "${'$'}parent" || exit 1
                cat > $pathArg || exit 1
                if [ -d $pathArg ]; then entry_type=d; else entry_type=f; fi
                entry_size=${'$'}(stat -c '%s' -- $pathArg) || exit 1
                entry_mtime=${'$'}(stat -c '%Y' -- $pathArg) || exit 1
                printf '%s\0%s\0%s\0%s\0' "${'$'}entry_type" "${'$'}entry_size" "${'$'}entry_mtime" $pathArg
            """.trimIndent(),
            stdin = text.toByteArray(Charsets.UTF_8),
        )
        return result.stdout.parseEntry()
    }

    /** Null means PRoot owns path resolution. Never retry a failed host write through the shell. */
    private fun writeWorkspaceFile(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry? {
        val prefix = "${layout.workspaceDir}/"
        if (!path.startsWith(prefix)) return null
        // Resolve bind mounts before touching the host. Do not canonicalize away a symlink.
        val location = manager.resolveRootfsPath(root, path, hostAccess, extraMounts)
        if (location.rootDir != manager.filesDir(root) || location.relativePath != path.removePrefix(prefix)) return null
        manager.requireMountsAvailable(extraMounts)
        val boundaryRoot = manager.workspaceDir(root).toPath().toAbsolutePath().normalize()
        val workspaceRoot = location.rootDir.toPath().toAbsolutePath().normalize()
        val target = workspaceRoot.resolve(location.relativePath).normalize()
        if (!workspaceRoot.startsWith(boundaryRoot) || !target.startsWith(workspaceRoot) || target == workspaceRoot) {
            return null
        }
        // Ignore OS ancestor symlinks above baseDir (e.g. Android /data/user/0 -> /data/data or macOS /var -> /private/var).
        if (target.hasSymbolicLinkFrom(boundaryRoot)) return null
        val permissions = if (Files.exists(target, NOFOLLOW_LINKS)) {
            require(overwrite) { "File already exists: $path" }
            require(Files.isRegularFile(target, NOFOLLOW_LINKS)) { "Path is not a file: $path" }
            require(Files.isWritable(target)) { "File is not writable: $path" }
            Files.getPosixFilePermissions(target, NOFOLLOW_LINKS)
        } else null

        val parent = requireNotNull(target.parent)
        Files.createDirectories(parent)
        check(!parent.hasSymbolicLinkFrom(boundaryRoot)) { "Workspace directory changed during write: $path" }
        val temp = parent.resolve(".workspace-${UUID.randomUUID()}.tmp")
        val bytes = text.toByteArray(Charsets.UTF_8)
        // Exclusive creation and writing use one open handle. Never reopen a temporary path for writes.
        val output = Files.newOutputStream(temp, CREATE_NEW, WRITE, NOFOLLOW_LINKS)
        try {
            output.use { it.write(bytes) }
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Workspace write cancelled")
            check(!target.hasSymbolicLinkFrom(boundaryRoot)) { "Workspace path changed during write: $path" }
            val attributes = Files.getFileAttributeView(temp, PosixFileAttributeView::class.java, NOFOLLOW_LINKS)
            if (permissions != null) attributes.setPermissions(permissions)
            val modified = attributes.readAttributes().lastModifiedTime().toMillis()
            if (overwrite) {
                Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } else if (Build.VERSION.SDK_INT >= 30) {
                // Android can deny hard links even in app-private storage. Never replace a racing creator.
                val error = WorkspaceRename.publish(temp.toString().encodeToByteArray(), target.toString().encodeToByteArray())
                if (error != 0) throw IOException("Cannot create $path without replacing it (errno $error)")
            } else {
                // Older Android and host JVM: hard linking also fails if the destination exists.
                Files.createLink(target, temp)
            }
            return WorkspaceFileEntry(path, target.fileName.toString(), false, bytes.size.toLong(), modified)
        } finally {
            // Cleanup failure after publication must not turn a successful write into a retry.
            temp.toFile().delete()
        }
    }

    private fun Path.hasSymbolicLinkFrom(boundary: Path): Boolean {
        require(startsWith(boundary)) { "Path $this is outside $boundary" }
        if (Files.isSymbolicLink(boundary)) return true
        if (this == boundary) return false
        var current = boundary
        for (segment in boundary.relativize(this)) {
            current = current.resolve(segment)
            if (Files.isSymbolicLink(current)) return true
        }
        return false
    }

    override fun localFile(area: WorkspaceStorageArea, path: String): File {
        manager.ensureWorkspace(root)
        return manager.resolveFile(root, path, area)
    }

    override fun localAbsoluteFile(path: String): File =
        manager.resolveRootfsFile(root, path, hostAccess = hostAccess, extraMounts = extraMounts)

    override fun executeCommand(
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
    ): WorkspaceCommandResult {
        manager.ensureWorkspace(root)
        return manager.executeCommand(
            root = root,
            command = command,
            cwd = cwd,
            timeoutMillis = timeoutMillis,
            stdin = stdin,
            shellCompatibilityMode = shellCompatibilityMode,
            hostAccess = hostAccess,
            extraMounts = extraMounts,
        )
    }

    override fun startBackgroundCommand(command: String, cwd: String, id: String): WorkspaceBackgroundCommand {
        manager.ensureWorkspace(root)
        return manager.startBackgroundCommand(
            root = root,
            command = command,
            cwd = cwd,
            id = id,
            shellCompatibilityMode = shellCompatibilityMode,
            hostAccess = hostAccess,
            extraMounts = extraMounts,
        )
    }

    private fun runCommand(action: String, command: String, stdin: ByteArray?): WorkspaceCommandResult {
        val result = executeCommand(command, cwd = "", WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS, stdin)
        if (result.timedOut) {
            error("$action timed out")
        }
        if (result.exitCode != 0) {
            val message = result.stderr.ifBlank { result.stdout }.trim()
            error(if (message.isBlank()) "$action failed with exit code ${result.exitCode}" else message)
        }
        if (result.truncated) {
            error("$action output is too large")
        }
        return result
    }

    private fun String.parseEntry(): WorkspaceFileEntry {
        val fields = split('\u0000').dropLastWhile { it.isEmpty() }
        require(fields.size == 4) { "Invalid file metadata output" }
        val (type, size, mtime, path) = fields
        return WorkspaceFileEntry(
            path = path,
            name = path.trimEnd('/').substringAfterLast('/').ifBlank { "/" },
            isDirectory = type == "d",
            sizeBytes = size.toLongOrNull() ?: error("Invalid file size: $size"),
            updatedAt = (mtime.toLongOrNull() ?: error("Invalid file mtime: $mtime")) * 1_000L,
        )
    }
}

@Keep
private object WorkspaceRename {
    init { System.loadLibrary("workspace") }

    external fun publish(source: ByteArray, target: ByteArray): Int
}
