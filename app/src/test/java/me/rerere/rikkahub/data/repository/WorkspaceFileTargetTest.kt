package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.WorkspaceStorageArea
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class WorkspaceFileTargetTest {
    @Test
    fun `a picker destination survives renaming but never changes workspace host or mount`() {
        val workspace = WorkspaceEntity(id = "id", root = "root", name = "one", createdAt = 1, updatedAt = 1)
        val target = WorkspaceFileTarget(workspace, WorkspaceStorageArea.LINUX, "root/notes")
        val renamed = workspace.copy(name = "two", updatedAt = 2)
        assertSame(renamed, target.requireCurrent(renamed))
        assertEquals(WorkspaceStorageArea.LINUX, target.area)
        assertEquals("root/notes", target.path)
        for (invalid in listOf(
            null,
            workspace.copy(id = "another"),
            workspace.copy(root = "other"),
            workspace.copy(createdAt = 2),
            workspace.copy(storageMounts = "[{}]"),
            workspace.copy(type = "SSH"),
        )) {
            assertThrows(WorkspaceTargetChangedException::class.java) { target.requireCurrent(invalid) }
        }
        val ssh = workspace.copy(type = "SSH", sshConfig = "first")
        val remote = WorkspaceFileTarget(ssh, WorkspaceStorageArea.FILES, "docs")
        assertThrows(WorkspaceTargetChangedException::class.java) { remote.requireCurrent(ssh.copy(sshConfig = "second")) }
    }
}
