package me.rerere.rikkahub.service
import me.rerere.rikkahub.data.db.entity.toolApprovalOverrides
import me.rerere.rikkahub.data.db.entity.capabilities
import me.rerere.rikkahub.data.ai.tools.WorkspaceFileWriteToolNames
import me.rerere.rikkahub.data.ai.tools.WorkspaceToolDefaultApprovals
import me.rerere.rikkahub.data.ai.tools.accessKey
import me.rerere.rikkahub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity

internal fun WorkspaceEntity.collaborationWorkspace(): CollaborationWorkspace {
    val overrides = toolApprovalOverrides()
    val approvals = WorkspaceToolDefaultApprovals.keys.filter {
        (it !in WorkspaceFileWriteToolNames || capabilities().fileWriteTools) && resolveWorkspaceToolApproval(it, overrides)
    }
    return CollaborationWorkspace(accessKey(), name, approvals)
}
