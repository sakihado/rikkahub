package me.rerere.rikkahub.data.ai.subagent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.DelegationStamp
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class SubagentSourceTest {
    private val id = Uuid.random()
    private val workspace = WorkspaceEntity(
        id = id.toString(), name = "project", root = "private-root", createdAt = 1L, updatedAt = 1L,
        shellStatus = WorkspaceShellStatus.READY.name,
    )
    private val selection = SourceSelection(Uuid.random(), 0, Uuid.random(), 0)
    private val source = Evidence("/workspace/src/Main.kt", 6)
    private val stamp = DelegationStamp("bound", 1, selection.run, "Provider · reviewer", workspace.sourceRef())

    private fun receipt(evidence: Evidence = source, binding: DelegationStamp = stamp): SubagentTask {
        val result = SubagentResult(selection.run, selection.parent, "explore", "reviewer", "completed", "ok", null,
            listOf(evidence), 2, 1, null, 500)
        val call = UIMessagePart.Tool(
            "id", "delegate_task", Json.encodeToString(DelegateTask("explore", "inspect", "/workspace/src")),
            output = listOf(UIMessagePart.Text(Json.encodeToString(result))),
            approvalState = ToolApprovalState.Approved, delegation = binding,
        )
        val message = UIMessage.assistant("").copy(id = selection.parent, parts = listOf(call))
        return checkNotNull(Json.decodeFromString<UIMessage>(Json.encodeToString(message)).subagentTask(0))
    }

    @Test
    fun `persisted metadata is bounded and absent on legacy stamps`() {
        val task = receipt()
        assertEquals(stamp.modelLabel, task.modelLabel)
        assertEquals(workspace.sourceRef(), task.workspaceRef)
        assertFalse(Json.encodeToString(stamp).contains(workspace.root))
        val legacy = Json.decodeFromString<DelegationStamp>("""{"scope":"bound","starts":1,"runId":"${selection.run}"}""")
        val old = receipt(binding = legacy)
        assertEquals("reviewer", old.result?.model)
        assertNull(old.workspaceRef)
        assertFalse(Json.encodeToString(legacy).contains("workspaceRef"))
        assertFalse(Json.encodeToString(legacy).contains("modelLabel"))
    }

    @Test
    fun `only the selected citation yields seven bounded lines and one highlight`() = runBlocking {
        val task = receipt()
        val lines = selection.readPreview({ task to id }, { workspace.copy(updatedAt = 99) }) { _, path, valid ->
            assertEquals(source.location, path)
            assertTrue(valid())
            (1..13).joinToString("\n") { if (it == 6) "a".repeat(319) + "🍀" else "line $it" }
        }
        assertEquals((3..9).toList(), lines?.map { it.number })
        assertEquals(SourceLine(6, "a".repeat(319), true), lines?.single { it.cited })
        assertNull(selection.readPreview({ task to id }, { workspace }) { _, _, _ -> "shorter now" })
    }

    @Test
    fun `missing identity stale selection wrong subtree and changed workspace never open the file`() = runBlocking {
        suspend fun rejected(
            entry: SourceSelection = selection,
            task: SubagentTask = receipt(),
            entity: WorkspaceEntity = workspace,
        ) {
            assertNull(entry.readPreview({ task to id }, { entity }) { _, _, _ -> error("unexpected read") })
        }
        rejected(selection.copy(parent = Uuid.random()))
        rejected(selection.copy(run = Uuid.random()))
        rejected(selection.copy(source = 1))
        rejected(task = receipt().copy(workspaceRef = null))
        rejected(task = receipt(Evidence("/workspace/src2/x")))
        rejected(task = receipt(Evidence("/workspace/src/../x")))
        for (changed in listOf(
            workspace.copy(id = Uuid.random().toString()), workspace.copy(type = "SSH"),
            workspace.copy(root = "other"), workspace.copy(createdAt = 2), workspace.copy(storageMounts = "[{}]"),
            workspace.copy(shellStatus = WorkspaceShellStatus.DISABLED.name),
            workspace.copy(toolApprovals = """{"workspace_read_file":true}"""),
        )) rejected(entity = changed)
    }

    @Test
    fun `branch or binding revoked during lookup or read cannot return content`() = runBlocking {
        val task = receipt()
        var current: Pair<SubagentTask, Uuid>? = task to id
        assertNull(selection.readPreview({ current }, { current = null; workspace }) { _, _, _ -> error("revoked") })
        current = task to id
        assertNull(selection.readPreview({ current }, { workspace }) { _, _, valid ->
            assertTrue(valid())
            current = task to Uuid.random()
            assertFalse(valid())
            "private\n".repeat(9)
        })
    }
}
