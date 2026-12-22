package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.WorkspaceStorageMount
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceType

/**
 * Workspace 系统提示注入转换器
 *
 * 当助手绑定了一个 shell 已就绪的 workspace 时, 在系统提示词中追加一段引导,
 * 让模型了解 workspace 环境与 workspace_* 工具的使用方式。
 * 提示中包含实际使用的 shell 与发行版, 避免模型默认按 bash / apt 来写命令。
 * 本地工作区同时读取 ~/.agents、/workspace 和会话当前目录中的 AGENTS.md 作为工作区指令。
 * 远程工作区不读取 AGENTS.md, shell 与发行版读到一次后缓存 (见 [RemoteEnvironmentCache]),
 * 连不上时只注入一段说明, 不阻塞对话。
 */
class WorkspaceReminderTransformer(
    private val workspaceRepository: WorkspaceRepository,
) : InputMessageTransformer {
    private val environments = WorkspaceEnvironmentReader()

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val workspaceId = ctx.assistant.workspaceId?.toString() ?: return messages
        val snapshot = environments.capture(workspaceRepository, workspaceId, ctx.workspaceCwd, ctx.workspaceHostAccess)
            ?: return messages
        return messages.withPrompt(snapshot.renderPrompt())
    }

    // 追加到第一条 system 消息; 若不存在则插入一条
    private fun List<UIMessage>.withPrompt(prompt: String): List<UIMessage> {
        val systemIndex = indexOfFirst { it.role == MessageRole.SYSTEM }
        return if (systemIndex >= 0) {
            toMutableList().apply {
                this[systemIndex] = this[systemIndex]
                    .appendText("\n\n$prompt")
                    .copy(isSynthetic = true)
            }
        } else {
            listOf(UIMessage.system(prompt).copy(isSynthetic = true)) + this
        }
    }
}

internal fun WorkspaceEnvironmentSnapshot.renderPrompt(): String {
    val environment = shellEnvironment ?: return buildUnreachablePrompt(this)
    return when (type) {
        WorkspaceType.LOCAL -> buildWorkspacePrompt(this, environment) + buildAgentsPrompt(instructions)
        WorkspaceType.SSH -> buildSshWorkspacePrompt(this, environment)
    }
}

private fun buildAgentsPrompt(instructions: List<WorkspaceInstruction>): String {
    if (instructions.isEmpty()) return ""
    return buildString {
        appendLine()
        appendLine()
        appendLine("<workspace_instructions>")
        appendLine("Follow the AGENTS.md instructions below.")
        instructions.forEach { (path, content) ->
            appendLine()
            appendLine("AGENTS.md source: $path")
            appendLine(content)
        }
        append("</workspace_instructions>")
    }
}

private fun buildWorkspacePrompt(
    workspace: WorkspaceEnvironmentSnapshot,
    environment: WorkspaceShellEnvironment,
): String = buildString {
    val (shell, distro) = environment
    val hostAccess = workspace.hostAccess
    val cwd = workspace.cwd
    appendLine("<workspace>")
    appendLine(
        "You have access to a persistent Linux workspace named \"${workspace.name}\", running in a sandboxed proot rootfs environment."
    )
    appendLine(
        "- The workspace files area is mounted at `/workspace`. Use it as your working directory; files written there persist across turns of this conversation."
    )
    appendLine(
        "- All paths passed to workspace tools must be absolute and inside the Rootfs (for example `/workspace/notes.md`)."
    )
    if (distro != null) {
        appendLine(
            "- The Rootfs distribution is $distro. Use its native package manager when you need to install missing tools."
        )
    }
    appendShellLine(shell)
    appendLine("- Available tools:")
    appendLine("  - `workspace_read_file`: read file contents.")
    appendLine(
        "  - `workspace_write_file` / `workspace_edit_file`: create files, or make precise edits to existing files."
    )
    appendLine("  - `workspace_shell`: run shell commands (the files area is mounted at /workspace).")
    appendLine(
        "  - `workspace_shell_output` / `workspace_shell_kill`: read the output of, or stop, a command started with `run_in_background`."
    )
    appendLine(
        "  - `workspace_export_file`: export a file from the workspace to the user's phone `Download/RikkaHub` folder (prompts the user for approval)."
    )
    appendLine(
        "- Start long-running commands such as dev servers, watchers or long builds with `run_in_background` instead of appending `&`: processes left running with `&` are killed when the shell call returns. When a background command finishes you are notified with its exit code and the last lines of its output, so do not poll it; keep working on anything that does not depend on it, or end your reply if there is nothing else to do."
    )
    appendLine(
        "- Prefer `workspace_shell` for tasks that standard Unix tools handle well, and prefer `workspace_edit_file` for targeted edits over rewriting whole files."
    )
    appendLine(
        "- The skills directory is mounted at `/skills`. Each skill is a subdirectory `/skills/<skill-name>/` containing a `SKILL.md` (with `name` and `description` frontmatter) plus any supporting files. Read a skill's `SKILL.md` before using it, and follow its instructions."
    )
    appendLine(
        "- Built-in skills shipped with the app are mounted at `/builtin_skills/<skill-name>/` with the same layout. Treat `/builtin_skills` as READ-ONLY: you may read files and run scripts there, but never modify, overwrite, or delete anything. A skill in `/skills` with the same name overrides the built-in one."
    )
    appendLine(
        "- Files the user uploaded are mounted at `/upload`. Treat `/upload` as READ-ONLY: read uploaded files from `/upload/<file-name>`, but never modify, overwrite, or delete anything there. If you need to change an uploaded file, copy it into `/workspace` first and edit the copy."
    )
    appendLine(
        "- When you need to deliver a build artifact or generated file to the user's phone, write it inside `/workspace` first and call `workspace_export_file` to export it to `Download/RikkaHub` with user approval."
    )
    val storageMounts = workspace.storageMounts
    val (lockedStorageMounts, writableStorageMounts) = if (hostAccess) {
        storageMounts.partition { mount ->
            val normalized = mount.path.trimEnd('/')
            normalized == "/sdcard" ||
                normalized.startsWith("/sdcard/") ||
                normalized == "/storage/emulated/0" ||
                normalized.startsWith("/storage/emulated/0/")
        }
    } else {
        emptyList<WorkspaceStorageMount>() to storageMounts
    }
    if (hostAccess) {
        appendLine(
            "- Read-Only Phone Storage (`/sdcard` and `/storage/emulated/0`): Mounted strictly READ-ONLY (`EROFS`) for this conversation. You may inspect, search, or copy files from `/sdcard` into `/workspace`, but any attempt to write, modify, rename, or delete files under `/sdcard` or `/storage/emulated/0` will fail with `Read-only file system`. Use `workspace_export_file` to export artifacts to `Download/RikkaHub`."
        )
        if (lockedStorageMounts.isNotEmpty()) {
            val lockedList = lockedStorageMounts.joinToString(", ") { "`${it.path}`" }
            appendLine(
                "  Note: Even though this workspace also configures shared storage mounts ($lockedList), read-only host access is active in this conversation so all paths under `/sdcard` and `/storage/emulated/0` are strictly READ-ONLY right now. Do not attempt to write there directly; write into `/workspace` and call `workspace_export_file` instead."
            )
        }
        appendLine(
            "- Read-Only Android Host Probe (`host-sh`): Inside `workspace_shell`, run `host-sh \"<readonly_android_query>\"` to execute a single read-only Android diagnostic command (UID 2000 shell: `getprop`, `dumpsys <service>`, `pm list/path/dump`, `settings get/list`, `logcat -d`, `wm size/density`, `ps`, `df`) and pipe its stdout into Linux tools (`python3`, `jq`, `awk`, `grep`). Shell operators (`|`, `;`, `>`, `\$`) are not allowed inside the `host-sh` argument itself; always pipe and filter in the outer `workspace_shell`."
        )
    }
    if (writableStorageMounts.isNotEmpty()) {
        appendLine(
            "- The user mounted these directories from the phone's shared storage at the same paths, so files there are the user's real files (also visible to other apps). Be careful when modifying or deleting anything there:"
        )
        writableStorageMounts.forEach { mount ->
            appendLine("  - `${mount.path}`")
        }
        // 实测: 共享存储 (FUSE) 拒绝建软链接; PRoot 的 link2symlink 模拟硬链接时会先把原文件改名成 .l2s.*,
        // 建软链接失败后不回滚, 原文件名就消失了
        appendLine(
            "  These directories are on Android shared storage, which supports neither symbolic nor hard links. Never run `ln` there: a failed hard link renames the original file to a hidden `.l2s.*` file. Tools that create links (such as git, which hard-links object files, or package managers) can break there, so run them in `/workspace` and copy the results back."
        )
    }
    if (!cwd.isNullOrBlank()) {
        appendLine(
            "- Current working directory: `$cwd`. Use this as the default context for file operations and shell commands."
        )
    }
    append("</workspace>")
}

private fun buildSshWorkspacePrompt(
    workspace: WorkspaceEnvironmentSnapshot,
    environment: WorkspaceShellEnvironment,
): String = buildString {
    val (shell, distro) = environment
    val layout = workspace.layout
    val cwd = workspace.cwd
    val address = workspace.sshEndpoint?.address ?: "the remote host"
    appendLine("<workspace>")
    appendLine(
        "You have access to a persistent remote workspace named \"${workspace.name}\" on a real machine, reached over SSH as `$address`."
    )
    appendLine(
        "- The workspace directory is `${layout.workspaceDir}`. Use it as your working directory; files written there persist across turns of this conversation."
    )
    appendLine(
        "- All paths passed to workspace tools must be absolute paths on the remote machine (for example `${layout.workspaceDir}/notes.md`)."
    )
    appendLine(
        "- This is not a sandbox: commands run with the SSH user's real permissions and can affect other data and services on the machine. Avoid destructive or system-wide changes unless the user asks for them."
    )
    if (distro != null) {
        appendLine("- The remote operating system is $distro.")
    }
    appendShellLine(shell)
    appendLine("- Available tools:")
    appendLine("  - `workspace_read_file`: read file contents.")
    appendLine("  - `workspace_shell`: run shell commands on the remote machine (defaults to the workspace directory).")
    appendLine(
        "- There are no file write or edit tools in this workspace. Create and modify files with `workspace_shell`, for example a quoted heredoc (`cat > file <<'EOF'`) for new content, or `sed`, `patch` or a short script for targeted edits. Prefer targeted edits over rewriting whole files."
    )
    if (!cwd.isNullOrBlank()) {
        appendLine(
            "- Current working directory: `$cwd`. Use this as the default context for file operations and shell commands."
        )
    }
    append("</workspace>")
}

private fun buildUnreachablePrompt(workspace: WorkspaceEnvironmentSnapshot): String =
    buildString {
        val address = workspace.sshEndpoint?.address
        appendLine("<workspace>")
        appendLine(
            "You are bound to a workspace named \"${workspace.name}\"" +
                (address?.let { " on `$it`" } ?: "") +
                " with directory `${workspace.layout.workspaceDir}`, but it is currently unreachable."
        )
        appendLine(
            "- Workspace tools will fail until the connection is restored. If the user asks you to work in the workspace, tell them it is unreachable."
        )
        append("</workspace>")
    }

private fun StringBuilder.appendShellLine(shell: String) {
    if (shell.substringAfterLast('/') == "bash") {
        appendLine("- `workspace_shell` runs commands with `$shell`.")
    } else {
        appendLine(
            "- `workspace_shell` runs commands with `$shell`, a POSIX shell. Bash is not installed, so avoid bash-only syntax such as arrays, here-strings (`<<<`) and brace expansion."
        )
    }
}

private fun UIMessage.appendText(extra: String): UIMessage {
    val updatedParts = parts.toMutableList()
    val firstTextIndex = updatedParts.indexOfFirst { it is UIMessagePart.Text }
    if (firstTextIndex >= 0) {
        val text = updatedParts[firstTextIndex] as UIMessagePart.Text
        updatedParts[firstTextIndex] = text.copy(text = text.text + extra)
    } else {
        updatedParts.add(UIMessagePart.Text(extra))
    }
    return copy(parts = updatedParts)
}
