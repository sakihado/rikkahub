package me.rerere.rikkahub.data.ai.transformers

import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.SshWorkspaceSettings
import me.rerere.rikkahub.data.repository.TurnEnvironmentFiles
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

class WorkspaceReminderTransformerTest {

    @Test
    fun `os-release should prefer pretty name`() {
        val content = """
            NAME="Alpine Linux"
            ID=alpine
            VERSION_ID=3.24.1
            PRETTY_NAME="Alpine Linux v3.24"
            HOME_URL="https://alpinelinux.org/"
        """.trimIndent()
        assertEquals("Alpine Linux v3.24", parseOsReleaseName(content))
    }

    @Test
    fun `os-release should fall back to name and version`() {
        val content = """
            # comment
            NAME='Ubuntu'
            VERSION_ID="24.04"
        """.trimIndent()
        assertEquals("Ubuntu 24.04", parseOsReleaseName(content))
    }

    @Test
    fun `os-release without name should return null`() {
        assertNull(parseOsReleaseName("ID=unknown\nnot a key value line\n"))
    }

    @Test
    fun `os-release name should be sanitized and truncated`() {
        val name = parseOsReleaseName("PRETTY_NAME=\"Distro\u0007 ${"x".repeat(200)}\"")!!
        assertEquals(80, name.length)
        assertEquals("Distro x", name.take(8))
    }

    @Test
    fun `remote environment should be loaded once per config`() = runTest {
        val cache = RemoteEnvironmentCache()
        var loads = 0
        val load = suspend { WorkspaceShellEnvironment("/bin/bash", "Debian ${++loads}") }

        assertEquals("Debian 1", cache.get("w", "config-a", load).getOrThrow().distro)
        assertEquals("Debian 1", cache.get("w", "config-a", load).getOrThrow().distro)
        // 连接配置改了, 可能已经换了一台机器
        assertEquals("Debian 2", cache.get("w", "config-b", load).getOrThrow().distro)
        assertEquals(2, loads)
    }

    @Test
    fun `remote failure should be reused until it expires`() = runTest {
        var now = 0L
        val cache = RemoteEnvironmentCache(failureTtlMillis = 60_000, now = { now })
        var loads = 0
        val failing = suspend {
            loads++
            throw IOException("unreachable")
        }

        assertTrue(cache.get("w", "config", failing).isFailure)
        now = 59_999
        assertTrue(cache.get("w", "config", failing).isFailure)
        assertEquals(1, loads)

        now = 60_000
        val recovered = cache.get("w", "config") { WorkspaceShellEnvironment("/bin/sh", null) }
        assertEquals("/bin/sh", recovered.getOrThrow().shell)
    }

    @Test
    fun `same size replacement with preserved timestamp refreshes local instructions`() {
        val files = TurnEnvironmentFiles()
        val dir = Files.createTempDirectory("turn-files").toFile()
        try {
            val guide = dir.resolve("AGENTS.md").apply { writeText("one") }
            assertEquals("one", files.read(guide, 3))
            val next = dir.resolve("new").apply { writeText("two") }
            Files.setLastModifiedTime(next.toPath(), Files.getLastModifiedTime(guide.toPath()))
            Files.move(next.toPath(), guide.toPath(), REPLACE_EXISTING)
            assertEquals("two", files.read(guide, 3))
            assertNull(files.read(guide, 2))
            Files.delete(guide.toPath())
            assertNull(files.read(guide, 3))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `local snapshot keeps host mount state and re-reads current directory instructions`() = runTest {
        val reader = WorkspaceEnvironmentReader()
        val workspace = WorkspaceEntity(
            id = "local", name = "Local test", root = "local",
            shellStatus = WorkspaceShellStatus.READY.name, createdAt = 0, updatedAt = 0,
        )
        val layout = WorkspaceLayout("/workspace", listOf("/workspace"), readOnlyRoots = listOf("/sdcard"))
        val reads = mutableListOf<Pair<String, Long>>()
        val text: suspend (String, Long) -> String = { path, limit ->
            reads += path to limit
            if (path == "/etc/os-release") "PRETTY_NAME='Ubuntu Fixture'" else "instructions for $path"
        }
        val first = reader.capture(workspace, layout, "project", true, shell = { "/bin/bash" }, readText = text)
        assertEquals(WorkspaceType.LOCAL, first.type)
        assertEquals(workspace.id, first.workspaceId)
        assertEquals(layout, first.layout)
        assertTrue(first.hostAccess)
        assertEquals("project", first.cwd)
        assertEquals(
            listOf(
                "/etc/os-release" to 16_384L,
                "/root/.agents/AGENTS.md" to 65_536L,
                "/workspace/AGENTS.md" to 65_536L,
                "/workspace/project/AGENTS.md" to 65_536L,
            ), reads,
        )
        val firstPrompt = first.staticPrompt() + first.instructionPrompt() + first.dynamicPrompt()
        assertTrue(firstPrompt.contains("Ubuntu Fixture"))
        assertEquals(first.staticPrompt(), first.copy(cwd = "other", instructions = emptyList()).staticPrompt())
        assertFalse(first.staticPrompt().contains("instructions for"))
        assertTrue(first.staticPrompt().contains("Read-Only Phone Storage"))
        assertTrue(firstPrompt.contains("Read-Only Phone Storage"))
        assertTrue(firstPrompt.contains("Current working directory: `project`"))
        assertTrue(firstPrompt.contains("instructions for /workspace/project/AGENTS.md"))

        reads.clear()
        val switched = reader.capture(workspace.copy(id = "other"), layout.copy(readOnlyRoots = emptyList()),
            cwd = null, requestedHostAccess = false, shell = { "/bin/sh" }, readText = text)
        assertFalse(switched.hostAccess)
        assertNull(switched.cwd)
        assertEquals(listOf("/etc/os-release", "/root/.agents/AGENTS.md", "/workspace/AGENTS.md"), reads.map { it.first })
        assertEquals("", switched.dynamicPrompt())
        val switchedPrompt = switched.staticPrompt() + switched.instructionPrompt()
        assertFalse(switchedPrompt.contains("Read-Only Phone Storage"))
        assertFalse(switchedPrompt.contains("/workspace/project"))
    }

    @Test
    fun `SSH snapshot uses cached shell and distro only and never captures credentials or host grants`() = runTest {
        val reader = WorkspaceEnvironmentReader()
        val settings = SshWorkspaceSettings(host = "example.invalid", username = "tester", port = 2200, remoteDir = "/project",
            encryptedPassword = "test-ciphertext-not-for-prompts")
        val workspace = WorkspaceEntity(id = "ssh", name = "Remote test", root = "ssh", createdAt = 0, updatedAt = 0,
            type = WorkspaceType.SSH.name, sshConfig = JsonInstant.encodeToString(settings))
        val layout = WorkspaceLayout("/project", listOf("/project"))
        var shells = 0
        val paths = mutableListOf<String>()
        suspend fun capture(cwd: String) = reader.capture(
            workspace, layout, cwd, true, shell = { shells++; "/bin/sh" },
            readText = { path, limit ->
                paths += path
                assertEquals(16_384L, limit)
                if (path == "/usr/lib/os-release") "NAME=Fixture" else null
            },
        )
        val before = capture("old")
        val after = capture("new")
        assertEquals(1, shells)
        assertEquals(listOf("/etc/os-release", "/usr/lib/os-release"), paths)
        assertEquals(WorkspaceType.SSH, after.type)
        assertEquals("new", after.cwd)
        assertFalse(after.hostAccess)
        assertTrue(after.instructions.isEmpty())
        assertTrue(after.storageMounts.isEmpty())
        assertEquals(2200, after.sshEndpoint?.port)
        assertEquals(before.shellEnvironment, after.shellEnvironment)
        val prompt = after.staticPrompt() + after.dynamicPrompt()
        assertTrue(prompt.contains("tester@example.invalid"))
        assertTrue(prompt.contains("Current working directory: `new`"))
        assertFalse(prompt.contains("AGENTS.md"))
        assertFalse(prompt.contains("Read-Only Phone Storage"))
        assertFalse((after.toString() + prompt).contains("test-ciphertext-not-for-prompts"))
    }

    @Test
    fun `unreachable SSH shell skips file probes and renders only a scoped warning`() = runTest {
        val reader = WorkspaceEnvironmentReader()
        val workspace = WorkspaceEntity(id = "failed", name = "Unavailable", root = "unused", createdAt = 0, updatedAt = 0,
            type = WorkspaceType.SSH.name)
        var fileProbes = 0
        var attempts = 0
        repeat(2) {
            val snapshot = reader.capture(
                workspace, WorkspaceLayout("/work", listOf("/work")), null, false,
                shell = { attempts++; throw IOException("private transport diagnostic") },
                readText = { _, _ -> fileProbes++; null },
            )
            assertNull(snapshot.shellEnvironment)
            assertTrue(snapshot.staticPrompt().contains("currently unreachable"))
            assertFalse(snapshot.staticPrompt().contains("private transport diagnostic"))
        }
        assertEquals(0, fileProbes)
        assertEquals(1, attempts)
    }

}
