package me.rerere.rikkahub.data.ai.subagent

import me.rerere.rikkahub.data.db.entity.toolApprovalOverrides
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType
import kotlin.uuid.Uuid

/** A click refers to one entry, not an arbitrary path supplied by a composable. */
internal data class SourceSelection(val parent: Uuid, val part: Int, val run: Uuid, val source: Int)

internal data class SourceLine(val number: Int, val text: String, val cited: Boolean)

/** Recheck the selected branch and workspace on both sides of IO. Old receipts have no file identity. */
internal suspend fun SourceSelection.readPreview(
    current: () -> Pair<SubagentTask, Uuid>?,
    load: suspend (String) -> WorkspaceEntity?,
    read: suspend (WorkspaceEntity, String, () -> Boolean) -> String,
): List<SourceLine>? = withContext(Dispatchers.IO) {
    val selected = current() ?: return@withContext null
    val (task, workspaceId) = selected
    if (task.parentId != parent || task.runId != run || task.status == TaskStatus.UNAVAILABLE) return@withContext null
    val result = task.result ?: return@withContext null
    val request = task.request ?: return@withContext null
    val root = directory(request) ?: return@withContext null
    val evidence = result.sources.getOrNull(source) ?: return@withContext null
    if (task.workspaceRef == null || !evidence.isValidFor(request.profile) || !within(evidence.location, root)) {
        return@withContext null
    }
    val workspace = load(workspaceId.toString()) ?: return@withContext null
    if (workspace.id != workspaceId.toString() || workspace.type != WorkspaceType.LOCAL.name ||
        workspace.shellStatus != WorkspaceShellStatus.READY.name || workspace.sourceRef() != task.workspaceRef ||
        resolveWorkspaceToolApproval("workspace_read_file", workspace.toolApprovalOverrides()) || current() != selected) {
        return@withContext null
    }
    val body = read(workspace, evidence.location) { current() == selected }
    val target = evidence.line ?: 1
    val start = maxOf(1, target - 3)
    val lines = body.lineSequence().drop(start - 1).take(7).mapIndexed { i, line ->
        SourceLine(start + i, line.bounded(320), start + i == target)
    }.toList()
    lines.takeIf { it.any(SourceLine::cited) && current() == selected }
}
