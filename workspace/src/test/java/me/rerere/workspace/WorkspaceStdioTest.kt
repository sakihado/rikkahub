package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceStdioTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `agent is a fixed argv with clean environment no login eval or mounts`() {
        val dir = temp.root
        val context = WorkspaceShellContext(
            "root", "never-a-command", "a file", dir, dir, dir, dir, 0,
            bindMounts = listOf(WorkspaceBindMount(dir, "/private")),
        )
        val args = ProotShellRunner(dir).agentCommand(context, "/tmp/id")
        assertEquals(listOf("/workspace/a file", "/tmp/id", "/usr/local/bin/rikka-acp"), args.takeLast(3))
        assertTrue(args.contains("/usr/bin/env") && args.contains("-i"))
        assertFalse(args.any { "never-a-command" in it || "eval" in it || ":/private" in it || it == "-l" })
        assertThrows(IllegalStateException::class.java) { WorkspaceManager(dir).openAgent("id", "/workspace", false) }
        val manager = WorkspaceManager(dir, shellRunner = ProotShellRunner(dir))
        listOf("/", "/workspace/../foo", "/workspace2", "/workspace//foo").forEach { cwd ->
            assertThrows(IllegalArgumentException::class.java) { manager.openAgent("id", cwd, false) }
        }
    }
}
