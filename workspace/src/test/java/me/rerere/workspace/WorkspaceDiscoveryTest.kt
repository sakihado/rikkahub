package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.concurrent.CancellationException

class WorkspaceDiscoveryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val manager by lazy { WorkspaceManager(tmp.newFolder("spaces")) }
    private val files by lazy { manager.ensureWorkspace("test"); manager.filesDir("test") }
    private val list = WorkspaceDiscovery("/workspace", recursive = true, name = "", limit = 50)

    @Test
    fun `recursive name filter does not prune parents and matches literal UTF8 lines`() {
        val src = files.resolve("src").apply { mkdir() }
        src.resolve("Code.KT").writeText("header\r\n\r\n中文 [a.*] 😀\rsecond")
        src.resolve("notes.txt").writeText("[a.*]")
        assertEquals(listOf(DiscoveryHit("/workspace/src", true)), manager.discover("test", list.copy(recursive = false)).hits)
        val filtered = list.copy(name = ".kt")
        assertEquals("/workspace/src/Code.KT", manager.discover("test", filtered).hits.single().path)
        val page = manager.discover("test", filtered.copy(query = "[A.*]", ignoreCase = true))
        assertEquals(DiscoveryHit("/workspace/src/Code.KT", false, 3, "中文 [a.*] 😀"), page.hits.single())
        assertFalse(page.truncated)
        assertTrue(manager.discover("test", filtered.copy(query = "[A.*]")).hits.isEmpty())
    }

    @Test
    fun `does not enter a bind shadow or walk through file and directory links`() {
        val outside = tmp.newFolder("outside")
        val file = outside.resolve("secret").apply { writeText("secret") }
        Files.createSymbolicLink(files.resolve("link").toPath(), outside.toPath())
        Files.createSymbolicLink(files.resolve("leaf").toPath(), file.toPath())
        files.resolve("mounted").apply { mkdir() }.resolve("shadow").writeText("secret")
        val mounts = listOf(WorkspaceBindMount(outside, "/workspace/mounted"))
        assertTrue(manager.discover("test", list.copy(query = "secret"), mounts).hits.isEmpty())
        assertTrue(manager.discover("test", list, mounts).hits.isEmpty())
        for (path in listOf("/workspace/../outside", "/workspace2", "/workspace/link", "/workspace/mounted", "/tmp", "src")) {
            assertThrows(IllegalArgumentException::class.java) { manager.discover("test", list.copy(path = path), mounts) }
        }
    }

    @Test
    fun `bad encoding binary oversized and generated directories are skipped and long matches bounded`() {
        files.resolve("bad").writeBytes(byteArrayOf(97, -1))
        files.resolve("binary").writeBytes(byteArrayOf(97, 0, 98))
        files.resolve("huge").writeText("a".repeat(512 * 1024 + 1))
        files.resolve(".git").apply { mkdir() }.resolve("notes").writeText("a")
        files.resolve("good").writeText("b".repeat(90_000) + "a" + "c".repeat(50_000))
        val page = manager.discover("test", list.copy(query = "a"))
        assertEquals(4, page.skipped)
        val snippet = checkNotNull(page.hits.single().snippet)
        assertTrue(snippet.length <= 205 && snippet.contains("a"))
    }

    @Test
    fun `workspace limits may tighten but never widen discovery budgets`() {
        val limited = WorkspaceManager(tmp.newFolder("limited"), WorkspaceConfig(maxReadBytes = 4, maxListEntries = 1))
        limited.ensureWorkspace("test")
        val root = limited.filesDir("test")
        root.resolve("small").writeText("hit")
        root.resolve("large").writeText("hit too long")
        val names = limited.discover("test", list)
        assertEquals(1, names.hits.size)
        assertTrue(names.truncated)
        val matches = limited.discover("test", list.copy(query = "hit"))
        assertEquals("/workspace/small", matches.hits.single().path)
        assertEquals(1, matches.skipped)
    }

    @Test
    fun `restricted read has no fallback across links mount shadows or the size cap`() {
        val outside = tmp.newFolder("external")
        val leaf = outside.resolve("a").apply { writeText("not shared") }
        files.resolve("a").writeText("safe")
        files.resolve("big").writeBytes(ByteArray(512 * 1024 + 1) { 65 })
        files.resolve("binary").writeBytes(byteArrayOf(65, 0))
        Files.createSymbolicLink(files.resolve("link").toPath(), outside.toPath())
        Files.createSymbolicLink(files.resolve("leaf").toPath(), leaf.toPath())
        files.resolve("mount").apply { mkdir() }.resolve("a").writeText("shadow")
        val mounts = listOf(WorkspaceBindMount(outside, "/workspace/mount"))
        assertEquals("safe", manager.readDiscoveredText("test", "/workspace/a", mounts))
        for (path in listOf("link/a", "leaf", "mount/a", "big", "binary", "../a")) {
            assertThrows(IllegalArgumentException::class.java) { manager.readDiscoveredText("test", "/workspace/$path", mounts) }
        }
        assertThrows(IllegalArgumentException::class.java) { manager.readDiscoveredText("test", "/root/a") }
    }

    @Test
    fun `early truncation and cancellation stop traversal`() {
        repeat(200) { files.resolve("$it.md").writeText("match") }
        var checks = 0
        val page = manager.discover("test", list.copy(limit = 5)) { checks++ }
        assertTrue(checks < 25)
        assertTrue(page.truncated)
        assertEquals(5, page.hits.size)
        assertThrows(CancellationException::class.java) {
            manager.discover("test", list) { if (++checks > 30) throw CancellationException("stop") }
        }
    }
}
