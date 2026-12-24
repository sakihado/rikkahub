package me.rerere.workspace

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Literal name and optional line search. The API never accepts host paths or shell patterns. */
data class WorkspaceDiscovery(
    val path: String,
    val recursive: Boolean,
    val name: String,
    val limit: Int,
    val query: String? = null,
    val ignoreCase: Boolean = false,
) {
    fun validate() {
        val root = WorkspaceManager.ROOTFS_WORKSPACE_DIR
        require(path == root || path.startsWith("$root/")) { "Use a directory under $root" }
        require(path.length <= 1024 && path.none { it.isISOControl() || it == '\\' } &&
            path.split('/').none { it == ".." || it == "." || it.startsWith(".l2s.") }) { "Invalid workspace path" }
        require(name.length <= 128 && limit in 1..100) { "Use a shorter name and a limit in 1..100" }
        require(query == null || (query.isNotBlank() && query.length <= 256 && query.none { it == '\n' || it == '\r' })) {
            "query must be a non-blank, single-line literal of at most 256 characters"
        }
    }
}

data class DiscoveryHit(val path: String, val directory: Boolean, val line: Int? = null, val snippet: String? = null)
data class DiscoveryPage(val hits: List<DiscoveryHit>, val skipped: Int, val truncated: Boolean)

private const val MAX_ENTRIES = 20_000
private const val MAX_BYTES = 24 * 1024 * 1024
private const val MAX_FILE = 512 * 1024
private val excluded = setOf(".git", ".gradle", "node_modules", "build", ".idea")

/** One bounded traversal per invocation. Never descend via a link, bind target or hidden PRoot link. */
internal class WorkspaceScanner(
    private val root: Path,
    private val request: WorkspaceDiscovery,
    private val excludedMounts: List<String>,
    config: WorkspaceConfig,
    private val checkActive: () -> Unit,
) {
    private val started = TimeSource.Monotonic.markNow()
    private val hits = mutableListOf<DiscoveryHit>()
    private val hitLimit = minOf(request.limit, if (request.query == null) config.maxListEntries else config.maxSearchResults)
    private val fileLimit = config.maxReadBytes.coerceIn(0L, MAX_FILE.toLong()).toInt()
    private var skipped = 0
    private var visited = 0
    private var remaining = MAX_BYTES
    private var truncated = false
    private val buffer by lazy { ByteBuffer.allocate(fileLimit + 1) }

    fun scan(): DiscoveryPage {
        checkActive()
        request.validate()
        val base = WorkspaceManager.ROOTFS_WORKSPACE_DIR
        val relative = request.path.removePrefix(base).trim('/')
        val start = root.resolve(relative).normalize()
        require(start.startsWith(root) && allowed(start) && Files.isDirectory(start, NOFOLLOW_LINKS)) {
            "Expected a local workspace directory without links or other mounts"
        }
        visit(start, 0)
        checkActive()
        return DiscoveryPage(hits, skipped, truncated)
    }

    /** Same containment and file limits as discovery, without PRoot fallback or chat attachments. */
    fun readText(): String {
        request.validate()
        checkActive()
        val relative = request.path.removePrefix(WorkspaceManager.ROOTFS_WORKSPACE_DIR).trim('/')
        val file = root.resolve(relative).normalize()
        require(file.startsWith(root) && allowed(file) && Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            "Expected a regular workspace file without links or other mounts"
        }
        return requireNotNull(readBounded(file)) { "Expected a small UTF-8 workspace file" }
    }

    private fun allowed(path: Path): Boolean {
        var current = root.parent
        if (Files.isSymbolicLink(current)) return false
        for (segment in current.relativize(path)) {
            current = current.resolve(segment)
            if (Files.isSymbolicLink(current)) return false
        }
        val absolute = virtual(path)
        return excludedMounts.none { absolute == it || absolute.startsWith("$it/") }
    }

    private fun virtual(path: Path) = (WorkspaceManager.ROOTFS_WORKSPACE_DIR + "/" + root.relativize(path)).trimEnd('/')

    private fun stop(): Boolean {
        checkActive()
        if (visited >= MAX_ENTRIES || started.elapsedNow() >= 5.seconds) truncated = true
        return truncated
    }

    private fun visit(dir: Path, depth: Int) {
        if (stop()) return
        if (!allowed(dir)) { skipped++; return }
        try {
            Files.newDirectoryStream(dir).use { entries ->
                for (entry in entries) {
                    if (stop()) return
                    visited++
                    val name = entry.fileName.toString()
                    if (name.startsWith(".l2s.") || name in excluded) { skipped++; continue }
                    try {
                        val path = virtual(entry)
                        if (path.length > 1024 || !allowed(entry)) { skipped++; continue }
                        val attrs = Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                        val matches = name.contains(request.name, ignoreCase = true)
                        if (attrs.isDirectory) {
                            if (matches && request.query == null) add(DiscoveryHit(path, true))
                            if (request.recursive && depth < 32) visit(entry, depth + 1)
                            else if (request.recursive) skipped++
                        } else if (attrs.isRegularFile && matches) {
                            if (request.query == null) add(DiscoveryHit(path, false))
                            else if (attrs.size() > fileLimit) skipped++
                            else search(entry, path, request.query)
                        }
                    } catch (_: IOException) {
                        skipped++
                    }
                }
            }
        } catch (_: DirectoryIteratorException) {
            skipped++
        } catch (_: IOException) {
            skipped++
        }
    }

    private fun add(hit: DiscoveryHit) {
        if (hits.size < hitLimit) hits += hit else truncated = true
    }

    private fun readBounded(entry: Path): String? {
        val bytes = buffer
        bytes.clear()
        bytes.limit(minOf(bytes.capacity(), remaining))
        if (!allowed(entry)) return null
        Files.newByteChannel(entry, READ, NOFOLLOW_LINKS).use { channel ->
            if (!allowed(entry)) return null
            while (bytes.hasRemaining()) {
                if (stop()) return null
                val count = channel.read(bytes)
                if (count < 0) break
                remaining -= count
            }
        }
        if (remaining == 0) { truncated = true; return null }
        if (bytes.position() > fileLimit) return null
        bytes.flip()
        val text = Charsets.UTF_8.newDecoder().decode(bytes).toString()
        return text.takeUnless { '\u0000' in it }
    }

    private fun search(entry: Path, path: String, query: String) {
        val text = readBounded(entry) ?: run { skipped++; return }
        for ((index, line) in text.lineSequence().withIndex()) {
            if (index % 256 == 0 && stop()) return
            val match = line.indexOf(query, ignoreCase = request.ignoreCase)
            if (match < 0) continue
            var from = maxOf(0, match - 80)
            var to = minOf(line.length, match + query.length + 120)
            if (from > 0 && line[from].isLowSurrogate()) from--
            if (to < line.length && line[to].isLowSurrogate()) to++
            val snippet = (if (from > 0) "…" else "") + line.substring(from, to) + (if (to < line.length) "…" else "")
            add(DiscoveryHit(path, false, index + 1, snippet))
            if (truncated) return
        }
    }
}
