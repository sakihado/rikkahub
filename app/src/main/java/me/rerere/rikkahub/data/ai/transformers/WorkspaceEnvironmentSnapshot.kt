package me.rerere.rikkahub.data.ai.transformers

import me.rerere.rikkahub.data.db.entity.isSsh
import me.rerere.rikkahub.data.db.entity.sshSettings
import me.rerere.rikkahub.data.db.entity.storageMountList
import android.util.Log
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.WorkspaceStorageMount
import me.rerere.rikkahub.data.repository.TurnEnvironmentFiles
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

/** Request-time data only: neither SSH credentials nor a backend/command handle belongs here. */
internal data class WorkspaceEnvironmentSnapshot(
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

internal data class WorkspaceSshEndpoint(val host: String, val port: Int, val username: String) {
    val address: String get() = "$username@$host"
}

internal data class WorkspaceInstruction(val path: String, val text: String)

internal class WorkspaceEnvironmentReader(
    private val remoteEnvironments: RemoteEnvironmentCache = RemoteEnvironmentCache(),
) {
    private val localFiles = TurnEnvironmentFiles()

    suspend fun capture(
        repository: WorkspaceRepository,
        workspaceId: String,
        cwd: String?,
        requestedHostAccess: Boolean,
    ): WorkspaceEnvironmentSnapshot? {
        val workspace = repository.getById(workspaceId) ?: return null
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) return null
        val hostAccess = !workspace.isSsh() && requestedHostAccess
        val layout = repository.layoutOf(workspace, hostAccess) ?: return null
        return capture(
            workspace, layout, cwd, hostAccess,
            shell = { repository.environmentShell(workspace) },
            readText = { path, maxBytes ->
                // Missing, oversized and unreadable files do not affect the rest of the reminder.
                try {
                    repository.environmentText(workspace, path, maxBytes, localFiles)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.d(TAG, "Skipping workspace file: $path", e)
                    null
                }
            },
            remoteFailure = { Log.w(TAG, "Workspace unreachable: $workspaceId", it) },
        )
    }

    internal suspend fun capture(
        workspace: WorkspaceEntity,
        layout: WorkspaceLayout,
        cwd: String?,
        requestedHostAccess: Boolean,
        shell: suspend () -> String,
        readText: suspend (String, Long) -> String?,
        remoteFailure: (Throwable) -> Unit = {},
    ): WorkspaceEnvironmentSnapshot {
        suspend fun probe() = WorkspaceShellEnvironment(
            shell = shell(), // Stop here on connection failure; don't try SFTP again in the same request.
            distro = OS_RELEASE_PATHS.firstNotNullOfOrNull { path -> readText(path, MAX_OS_RELEASE_BYTES)?.let(::parseOsReleaseName) },
        )

        if (workspace.isSsh()) {
            val environment = remoteEnvironments.get(workspace.id, workspace.sshConfig) { probe() }
            val endpoint = workspace.sshSettings()?.let { WorkspaceSshEndpoint(it.host, it.port, it.username) }
            return WorkspaceEnvironmentSnapshot(
                workspace.id, WorkspaceType.SSH, workspace.name, layout, cwd, hostAccess = false,
                shellEnvironment = environment.onFailure(remoteFailure).getOrNull(), sshEndpoint = endpoint,
            ) // No AGENTS.md, mount prompts or host-access probe on SSH.
        }

        val environment = probe()
        val instructions = instructionPaths(cwd).mapNotNull { path ->
            readText(path, MAX_AGENTS_BYTES)?.let { WorkspaceInstruction(path, it) }
        }
        return WorkspaceEnvironmentSnapshot(
            workspace.id, WorkspaceType.LOCAL, workspace.name, layout, cwd, requestedHostAccess, environment,
            storageMounts = workspace.storageMountList(), instructions = instructions,
        )
    }

    private fun instructionPaths(cwd: String?): Set<String> {
        // PRoot fixes HOME at /root and resolves a relative PWD against /workspace.
        val directory = Paths.get(WorkspaceManager.ROOTFS_WORKSPACE_DIR)
            .resolve(cwd?.takeIf { it.isNotBlank() } ?: ".")
            .normalize()
        return linkedSetOf(
            "${WorkspaceManager.ROOTFS_HOME_DIR}/.agents/AGENTS.md",
            "${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/AGENTS.md",
            directory.resolve("AGENTS.md").toString(),
        )
    }

    private companion object {
        const val TAG = "WorkspaceReminder"
        const val MAX_AGENTS_BYTES = 64L * 1024
        const val MAX_OS_RELEASE_BYTES = 16L * 1024
        val OS_RELEASE_PATHS = listOf("/etc/os-release", "/usr/lib/os-release")
    }
}

internal data class WorkspaceShellEnvironment(val shell: String, val distro: String?)

/**
 * 按工作区缓存远程执行环境。
 *
 * 读一次要好几次网络往返, 而每一步请求都要构建提示词; 远程环境很少变化, 读到后就一直沿用, 直到连接配置改变。
 * 连不上的结果只保留 [failureTtlMillis]: 期间的后续步骤不必每步都等连接超时, 过期后再重新尝试。
 */
internal class RemoteEnvironmentCache(
    private val failureTtlMillis: Long = DEFAULT_FAILURE_TTL_MS,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Entry(val config: String?, val result: Result<WorkspaceShellEnvironment>, val loadedAt: Long)

    private val entries = ConcurrentHashMap<String, Entry>()

    suspend fun get(
        workspaceId: String,
        config: String?,
        load: suspend () -> WorkspaceShellEnvironment,
    ): Result<WorkspaceShellEnvironment> {
        entries[workspaceId]
            ?.takeIf { it.config == config && (it.result.isSuccess || now() - it.loadedAt < failureTtlMillis) }
            ?.let { return it.result }
        val result = try {
            Result.success(load())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        entries[workspaceId] = Entry(config, result, now())
        return result
    }

    private companion object {
        const val DEFAULT_FAILURE_TTL_MS = 60_000L
    }
}

private const val MAX_DISTRO_NAME_LENGTH = 80

/** 从 os-release 内容中取发行版名称, 优先 PRETTY_NAME, 其次 NAME + VERSION_ID */
internal fun parseOsReleaseName(content: String): String? {
    val values = content.lineSequence()
        .map { it.trim() }
        .filter { !it.startsWith("#") && it.indexOf('=') > 0 }
        .associate { line ->
            line.substringBefore('=') to line.substringAfter('=').trim().removeSurrounding("\"").removeSurrounding("'")
        }
    val name = values["PRETTY_NAME"]?.takeIf { it.isNotBlank() }
        ?: listOfNotNull(values["NAME"], values["VERSION_ID"]).joinToString(" ")
    // 内容来自 Rootfs 内的文件, 拼进系统提示前去掉控制字符并限制长度
    return name.filterNot { it.isISOControl() }.trim().take(MAX_DISTRO_NAME_LENGTH).ifBlank { null }
}
