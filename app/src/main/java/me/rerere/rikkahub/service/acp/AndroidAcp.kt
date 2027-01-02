package me.rerere.rikkahub.service.acp

import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType



internal fun WorkspaceEntity?.supportsAcp(): Boolean = this != null &&
    type == WorkspaceType.LOCAL.name && shellStatus == WorkspaceShellStatus.READY.name

internal suspend fun WorkspaceRepository?.acpTarget(chat: Conversation): AcpTarget {
    val id = chat.config?.workspaceId ?: throw AcpException(AcpFailure.WORKSPACE)
    val workspace = this?.getById(id.toString()) ?: throw AcpException(AcpFailure.WORKSPACE)
    val root = WorkspaceManager.ROOTFS_WORKSPACE_DIR
    val cwd = chat.workspaceCwd ?: root
    if (!workspace.supportsAcp() || chat.workspaceHostAccess ||
        !validAcpDirectory(cwd)
    ) throw AcpException(AcpFailure.WORKSPACE)
    val fingerprint = "${workspace.id}:${workspace.root}:${workspace.createdAt}:${workspace.shellCompatibilityMode}:$cwd"
    return workspaceTarget(cwd, fingerprint) { openAgent(workspace, cwd) }
}
