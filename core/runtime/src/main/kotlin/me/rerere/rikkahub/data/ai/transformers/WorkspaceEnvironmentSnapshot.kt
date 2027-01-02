package me.rerere.rikkahub.data.ai.transformers
import me.rerere.rikkahub.data.model.WorkspaceStorageMount
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceType

/** Request-time data only: neither SSH credentials nor a backend/command handle belongs here. */
data class WorkspaceEnvironmentSnapshot(
    val workspaceId: String,
    val type: WorkspaceType,
    val name: String,
    val layout: WorkspaceLayout,
    val cwd: String?,
    val hostAccess: Boolean,
    val shellEnvironment: WorkspaceShellEnvironment?, // null means the SSH probe failed
    val sshEndpoint: WorkspaceSshEndpoint? = null,
    val storageMounts: List<WorkspaceStorageMount> = emptyList(),
    val instructions: List<WorkspaceInstruction> = emptyList(),
)

data class WorkspaceSshEndpoint(val host: String, val port: Int, val username: String) {
    val address: String get() = "$username@$host"
}

data class WorkspaceInstruction(val path: String, val text: String)


data class WorkspaceShellEnvironment(val shell: String, val distro: String?)
