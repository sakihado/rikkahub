package me.rerere.rikkahub.data.ai.subagent
import me.rerere.rikkahub.data.db.entity.toolApprovalOverrides
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType

/** A historical citation must not silently follow a rebind, root replacement or new mount. */
internal fun WorkspaceEntity.sourceRef(): String {
    val identity = listOf(id, type, createdAt.toString(), root, storageMounts)
    return MessageDigest.getInstance("SHA-256").digest(Json.encodeToString(identity).toByteArray()).toHexString()
}


internal fun WorkspaceEntity.childWorkspace(open: (() -> Boolean) -> ChildFiles): ChildWorkspace? {
    if (type != WorkspaceType.LOCAL.name || shellStatus != WorkspaceShellStatus.READY.name) return null
    return ChildWorkspace(id, root, createdAt, storageMounts,
        resolveWorkspaceToolApproval("workspace_read_file", toolApprovalOverrides()), sourceRef(), open)
}
internal fun WorkspaceRepository.childFiles(expected: WorkspaceEntity, cwd: String?, current: () -> Boolean) = ChildFiles(
    discover = { discover(expected, it, current) },
    read = { readDiscoveredText(expected, it, current) },
    confirmRead = resolveWorkspaceToolApproval("workspace_read_file", expected.toolApprovalOverrides()),
    cwd = cwd,
)
