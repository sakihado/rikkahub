package me.rerere.rikkahub.data.model
import kotlinx.serialization.Serializable

/**
 * 挂载进本地工作区 Rootfs 的共享存储目录, 以 JSON 列表存在 workspaces.storage_mounts 列。
 *
 * 在 Rootfs 内挂到与宿主机相同的路径 (如 /storage/emulated/0/Documents), AI 和用户看到的路径一致。
 * 需要「所有文件访问权限」才能真正读写, 没有权限时目录照样挂载, 但里面是空的或报 Permission denied。
 */
@Serializable
data class WorkspaceStorageMount(
    /** 共享存储上的绝对路径, 已经过 [normalizeStorageMountPath] 规范化 */
    val path: String,
    /** AI 写入该目录时免强制审批 */
    val writable: Boolean = false,
)
