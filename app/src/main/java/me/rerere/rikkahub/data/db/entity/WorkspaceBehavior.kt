package me.rerere.rikkahub.data.db.entity

import me.rerere.rikkahub.data.model.SshWorkspaceSettings
import me.rerere.rikkahub.data.model.WorkspaceStorageMount
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.MountAccess
import me.rerere.workspace.Workspace
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceCapabilities
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType
import me.rerere.workspace.ssh.SshWorkspaceBackend
import java.io.File

internal fun WorkspaceEntity.isSsh(): Boolean = type == WorkspaceType.SSH.name

internal fun WorkspaceEntity.capabilities(): WorkspaceCapabilities =
    runCatching { WorkspaceType.valueOf(type) }.getOrDefault(WorkspaceType.LOCAL).capabilities

internal fun WorkspaceEntity.sshSettings(): SshWorkspaceSettings? = sshConfig?.let { config ->
    runCatching { JsonInstant.decodeFromString<SshWorkspaceSettings>(config) }.getOrNull()
}

/** 工作区文件目录在执行环境内的绝对路径, 不需要连接即可得到, 供界面展示 */
internal fun WorkspaceEntity.workspaceDir(): String =
    if (isSsh()) {
        sshSettings()?.let { SshWorkspaceBackend.layoutOf(it.remoteDir).workspaceDir } ?: "/"
    } else {
        WorkspaceManager.ROOTFS_WORKSPACE_DIR
    }

internal fun WorkspaceEntity.storageMountList(): List<WorkspaceStorageMount> = runCatching {
    JsonInstant.decodeFromString<List<WorkspaceStorageMount>>(storageMounts)
}.getOrDefault(emptyList())

/** 叠加在全局挂载表之后的工作区自有挂载; 共享存储目录在 Rootfs 内挂到同一路径 */
internal fun WorkspaceEntity.extraBindMounts(): List<WorkspaceBindMount> =
    if (!capabilities().rootfs) {
        emptyList()
    } else {
        storageMountList().map { mount ->
            WorkspaceBindMount(
                source = File(mount.path),
                target = mount.path,
                access = if (mount.writable) MountAccess.WRITABLE_AUTO else MountAccess.WRITABLE_ASK,
            )
        }
    }

internal fun WorkspaceEntity.supportsTerminal(): Boolean =
    capabilities().terminal && shellStatus != WorkspaceShellStatus.DISABLED.name

internal fun WorkspaceEntity.toolApprovalOverrides(): Map<String, Boolean> = runCatching {
    JsonInstant.decodeFromString<Map<String, Boolean>>(toolApprovals)
}.getOrDefault(emptyMap())

internal fun WorkspaceEntity.toWorkspace(): Workspace = Workspace(
    id = id,
    name = name,
    root = root,
    shellStatus = runCatching { WorkspaceShellStatus.valueOf(shellStatus) }
        .getOrDefault(WorkspaceShellStatus.DISABLED),
    createdAt = createdAt,
    updatedAt = updatedAt,
    lastAccessAt = lastAccessAt,
)
