package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.db.entity.capabilities
import me.rerere.rikkahub.data.db.entity.toolApprovalOverrides
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.ApprovalGate.Requirement
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolFailure
import me.rerere.ai.core.beforeToolEffect
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.rikkahub.service.BackgroundShellTask
import me.rerere.rikkahub.utils.generateUnifiedDiff
import me.rerere.workspace.WorkspaceCapabilities
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceType
import org.koin.java.KoinJavaComponent.getKoin
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.uuid.Uuid

private const val SHELL_TIMEOUT_MAX_SECONDS = 600L
private const val MAX_READ_FILE_BYTES = 8L * 1024 * 1024
const val WORKSPACE_EXPORT_FILE_TOOL_NAME = "workspace_export_file"

val WorkspaceToolDefaultApprovals: Map<String, Boolean> = mapOf(
    "workspace_read_file" to false,
    "workspace_write_file" to false,
    "workspace_edit_file" to false,
    "workspace_shell" to true,
    WORKSPACE_EXPORT_FILE_TOOL_NAME to true,
)

/** 直接写文件的工具, 只在支持 [WorkspaceCapabilities.fileWriteTools] 的工作区提供 */
val WorkspaceFileWriteToolNames: Set<String> = setOf("workspace_write_file", "workspace_edit_file")

fun resolveWorkspaceToolApproval(name: String, overrides: Map<String, Boolean>): Boolean =
    overrides[name] ?: WorkspaceToolDefaultApprovals[name] ?: false

internal fun createWorkspaceTools(
    workspace: me.rerere.rikkahub.data.db.entity.WorkspaceEntity,
    workspaceRepository: WorkspaceRepository,
    cwd: String? = null,
    conversationId: Uuid? = null,
    backgroundShellManager: BackgroundShellManager? = null,
    hostAccess: Boolean = false,
    appContext: Context? = null,
    bindingIsCurrent: () -> Boolean = { true },
): List<Tool> {
    val workspaceId = workspace.id
    val layout = workspaceRepository.layoutOf(workspace, hostAccess) ?: return emptyList()
    val approvalOverrides = workspace.toolApprovalOverrides()
    fun needsApproval(name: String) = resolveWorkspaceToolApproval(name, approvalOverrides)

    // 后台命令按会话归属, 没有会话时不提供
    val background = backgroundShellManager
        ?.takeIf { workspace.capabilities().backgroundShell }
        ?.let { manager -> conversationId?.let { BackgroundShell(manager, it, bindingIsCurrent) } }

    val revoked = "The workspace binding or host access changed; request the tool again in the current workspace."
    suspend fun readText(path: String) = workspaceRepository.readTextInRootfs(workspaceId, path, hostAccess)
    return buildList {
        add(createReadFileTool(layout, ::needsApproval, ::readText) { path ->
            workspaceRepository.readImageInRootfs(workspaceId, path, hostAccess)
        })
        if (workspace.type == WorkspaceType.LOCAL.name) {
            addAll(workspaceDiscoveryTools(needsApproval("workspace_read_file")) { request ->
                workspaceRepository.discover(workspace, request, bindingIsCurrent)
            })
        }
        if (workspace.capabilities().fileWriteTools) {
            add(createWriteFileTool(layout, ::needsApproval) { path, text, overwrite ->
                workspaceRepository.writeAbsoluteText(workspaceId, path, text, overwrite, hostAccess)
            })
            add(createEditFileTool(layout, ::needsApproval, ::readText) { path, text ->
                // Reading and preparing a batch can suspend before the only write.
                if (!bindingIsCurrent()) throw ToolFailure(revoked)
                workspaceRepository.writeAbsoluteText(workspaceId, path, text, overwrite = true, hostAccess)
            })
        }
        add(createShellTool(workspaceId, layout, ::needsApproval, workspaceRepository, cwd, background, hostAccess))
        if (background != null) {
            add(createShellOutputTool(background.manager, background.conversationId))
            add(createShellKillTool(background))
        }
        if (appContext != null) {
            add(createExportFileTool(appContext, workspaceId, layout, ::needsApproval, workspaceRepository, hostAccess))
        }
    }.map { tool ->
        // The layout belongs to the turn that built the tool table. Never use its host mounts
        // after the live session has moved to another workspace or revoked that host grant.
        tool.copy(
            approvalPolicy = { args ->
                if (!bindingIsCurrent()) Requirement.Reject(revoked) else {
                    tool.approvalPolicy?.invoke(args) ?: confirmation(tool.needsApproval(args))
                }
            },
            execute = { args ->
                if (!bindingIsCurrent()) throw ToolFailure(revoked)
                tool.execute(args)
            },
        )
    }
}

private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "heif", "avif", "ico",
)

private fun String.isImagePath(): Boolean =
    substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

internal fun createReadFileTool(
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    readText: suspend (String) -> String,
    readImage: suspend (String) -> List<UIMessagePart>,
) = Tool(
    name = "workspace_read_file",
    isReadOnly = true,
    description = """
        Read a file using the assistant's bound workspace Rootfs. Paths must be absolute inside Rootfs.
        Use ${layout.workspaceDir} for the workspace files area.
        Supports UTF-8 text files and image files (png, jpg, jpeg, gif, webp, bmp, svg, heic, heif, avif, ico).
        Text is paged on line boundaries with original line endings. If hasMore, pass nextOffset as offset to continue.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                put("offset", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 1)
                    put("description", "First line of text to return (1-based, defaults to 1).")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 1)
                    put("description", "Maximum number of lines. Pages also have a JSON size limit.")
                })
            },
            required = listOf("path"),
        )
    },
    approvalPolicy = { workspaceFileApproval(layout, it, requiresConfirmation = needsApproval("workspace_read_file")) },
    // Image reads create chat attachments. Match the executor's normalized path, not the raw suffix.
    parallelRead = { input ->
        try {
            !workspaceFilePath(layout, input.jsonObject, "path").isImagePath()
        } catch (_: IllegalArgumentException) {
            false
        }
    },
    execute = { input ->
        val args = input.jsonObject
        val path = workspaceFilePath(layout, args, "path")
        if (path.isImagePath()) {
            readImage(path)
        } else {
            val offset = args.positiveInt("offset", 1)
            val limit = args.positiveInt("limit", Int.MAX_VALUE)
            listOf(UIMessagePart.Text(workspaceTextPage(path, readText(path), offset, limit)))
        }
    },
)

private fun JsonObject.positiveInt(name: String, default: Int): Int {
    val value = this[name] ?: return default
    return (value as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: throw ToolFailure("$name must be a positive integer")
}

internal fun createWriteFileTool(
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    writeAbsoluteText: suspend (String, String, Boolean) -> WorkspaceFileEntry,
) = Tool(
    name = "workspace_write_file",
    description = """
        Write a UTF-8 text file using the assistant's bound workspace Rootfs. Paths must be absolute inside Rootfs.
        Use ${layout.workspaceDir} for the workspace files area.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "UTF-8 text content to write")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to overwrite an existing file. Defaults to true.")
                })
            },
            required = listOf("path", "text"),
        )
    },
    approvalPolicy = { workspaceFileApproval(layout, it, writing = true, requiresConfirmation = needsApproval("workspace_write_file")) },
    execute = {
        val params = it.jsonObject
        val path = workspaceFilePath(layout, params, "path", writing = true)
        val text = (params["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw ToolFailure("text is required and must be a string")
        val overwrite = params["overwrite"]?.let { value ->
            (value as? JsonPrimitive)?.booleanOrNull ?: throw ToolFailure("overwrite must be a boolean")
        } ?: true
        val entry = writeAbsoluteText(path, text, overwrite)
        listOf(UIMessagePart.Text(entry.toJson().toString()))
    },
)

internal data class WorkspaceEdit(val oldText: String, val newText: String, val replaceAll: Boolean)

/** The pending card and the executor must interpret the same request, including invalid mixed forms. */
internal fun JsonObject.workspaceEdits(): List<WorkspaceEdit> {
    fun parse(item: JsonObject, label: String): WorkspaceEdit {
        fun text(key: String): String = requireNotNull((item[key] as? JsonPrimitive)?.takeIf { it.isString }?.content) {
            "$label$key must be a string"
        }
        val old = text("old_text")
        require(old.isNotEmpty()) { "${label}old_text must not be empty" }
        val all = item["replace_all"]?.let {
            requireNotNull((it as? JsonPrimitive)?.booleanOrNull) { "${label}replace_all must be a boolean" }
        } ?: false
        return WorkspaceEdit(old, text("new_text"), all)
    }

    val batch = this["edits"] ?: return listOf(parse(this, ""))
    require("old_text" !in this && "new_text" !in this && "replace_all" !in this) {
        "Provide either edits or a single old_text/new_text pair, not both"
    }
    require(batch is JsonArray && batch.isNotEmpty()) { "edits must be a non-empty array" }
    return batch.mapIndexed { index, item ->
        require(item is JsonObject) { "Edit ${index + 1} must be an object" }
        parse(item, "Edit ${index + 1}: ")
    }
}

internal fun createEditFileTool(
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    readText: suspend (String) -> String,
    writeAbsoluteText: suspend (String, String) -> WorkspaceFileEntry,
) = Tool(
    name = "workspace_edit_file",
    description = """
        Edit a UTF-8 text file using the assistant's bound workspace Rootfs. Paths must be absolute inside Rootfs.
        Use ${layout.workspaceDir} for the workspace files area.
        Provide either old_text and new_text or an ordered edits array for one file, not both.
        Each edit sees the previous edits. If any edit fails, nothing is written.
        By default old_text must occur exactly once; set replace_all=true to replace every occurrence.
        If no exact match is found, whitespace-tolerant line matching is attempted automatically.
    """.trimIndent().replace("\n", " "),
    parameters = {
        val fields = buildJsonObject {
            put("old_text", buildJsonObject {
                put("type", "string")
                put("description", "Exact text to replace")
            })
            put("new_text", buildJsonObject {
                put("type", "string")
                put("description", "Replacement text")
            })
            put("replace_all", buildJsonObject {
                put("type", "boolean")
                put("description", "Whether to replace every occurrence. Defaults to false.")
            })
        }
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                fields.forEach { (name, field) -> put(name, field) }
                put("edits", buildJsonObject {
                    put("type", "array")
                    put("description", "Non-empty list of replacements to apply in order, with one final write.")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", fields)
                        put("required", buildJsonArray { add("old_text"); add("new_text") })
                    })
                })
            },
            required = listOf("path"),
        )
    },
    approvalPolicy = { workspaceFileApproval(layout, it, writing = true, requiresConfirmation = needsApproval("workspace_edit_file")) },
    execute = editFile@{ input ->
        val params = input.jsonObject
        val path = workspaceFilePath(layout, params, "path", writing = true)
        val edits = beforeToolEffect("Provide old_text and new_text strings or a non-empty edits array, not both") {
            params.workspaceEdits()
        }
        val original = beforeToolEffect("Cannot read the file for editing; check the path and read access") { readText(path) }
        var updated = original
        var replacements = 0
        val strategies = linkedSetOf<String>()
        edits.forEachIndexed { index, edit ->
            currentCoroutineContext().ensureActive()
            val result = try {
                replaceText(updated, edit.oldText, edit.newText, edit.replaceAll)
            } catch (failure: ToolFailure) {
                throw ToolFailure("Edit ${index + 1} of ${edits.size}: ${failure.hint}")
            }
            // Validate every edit, but never rewrite a fuzzy match for an identical pair.
            if (edit.oldText == edit.newText || result.updated == updated) return@forEachIndexed
            updated = result.updated
            replacements += result.replacements
            if (result.strategy != ExactReplacer.name) strategies += result.strategy
        }
        if (updated == original) {
            return@editFile listOf(UIMessagePart.Text(buildJsonObject {
                put("path", path)
                put("status", "no_change")
                put("replacements", 0)
            }.toString()))
        }
        // One diff against the original, never an intermediate result or a second write.
        val metadata = beforeToolEffect("Cannot prepare the edit diff; check the file and reduce the edit size") {
            generateUnifiedDiff(original, updated, path)?.let { DiffMetadata(diff = it).toMetadata() }
        }
        currentCoroutineContext().ensureActive()
        val entry = writeAbsoluteText(path, updated)
        listOf(
            UIMessagePart.Text(
                text = buildJsonObject {
                    put("path", entry.path)
                    put("replacements", replacements)
                    if (strategies.isNotEmpty()) put("matchStrategy", strategies.joinToString(","))
                    put("sizeBytes", entry.sizeBytes)
                    put("updatedAt", entry.updatedAt)
                }.toString(),
                metadata = metadata,
            )
        )
    },
)

/**
 * 在不向容器开放 `/sdcard` 写权限的前提下，允许 AI 申请将工作区内生成的产物文件（APK / PDF / ZIP 等）
 * 经用户弹窗确认后由宿主安全流式导出到手机系统的 `Download/RikkaHub` 目录（无论当前会话是否开启 `/sdcard` 只读挂载均可用）。
 */
private fun createExportFileTool(
    appContext: Context,
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    hostAccess: Boolean,
) = Tool(
    name = WORKSPACE_EXPORT_FILE_TOOL_NAME,
    description = """
        Export a file from the workspace to the user's phone Downloads folder (`Download/RikkaHub`).
        Works even when phone storage is not mounted or mounted strictly read-only.
        Requires user approval in the chat UI before writing to device storage.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("source_path", buildJsonObject {
                    put("type", "string")
                    put("description", "Absolute path of the source file inside the workspace (e.g. ${layout.workspaceDir}/dist/app.apk)")
                })
                put("file_name", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional file name under Download/RikkaHub (plain file name without '/'). Defaults to source file's base name.")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Overwrite if a file with the same name already exists in Download/RikkaHub. Defaults to false (auto-renames with suffix).")
                })
            },
            required = listOf("source_path"),
        )
    },
    approvalPolicy = {
        workspaceFileApproval(layout, it, key = "source_path", requiresConfirmation = needsApproval(WORKSPACE_EXPORT_FILE_TOOL_NAME))
    },
    execute = { input ->
        val params = input.jsonObject
        val sourcePath = workspaceFilePath(layout, params, "source_path")
        val rawName = params.string("file_name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: sourcePath.substringAfterLast('/')
        val cleanName = sanitizeExportFileName(rawName)
        val overwrite = params["overwrite"]?.jsonPrimitive?.let {
            it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull()
        } ?: false

        // 先校验源文件存在且为普通文件
        val sizeBytes = workspaceRepository.absoluteFileSize(workspaceId, sourcePath, hostAccess)
        val exported = exportWorkspaceStreamToDownloads(
            context = appContext,
            fileName = cleanName,
            overwrite = overwrite,
        ) { outputStream ->
            workspaceRepository.exportAbsoluteFile(workspaceId, sourcePath, outputStream, hostAccess)
        }

        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("sourcePath", sourcePath)
                    put("exportedPath", exported.displayPath)
                    put("fileName", exported.finalName)
                    put("sizeBytes", sizeBytes)
                }.toString()
            )
        )
    },
)

private data class ExportedDownloadResult(
    val finalName: String,
    val displayPath: String,
)

internal fun sanitizeExportFileName(raw: String): String {
    require('/' !in raw && '\\' !in raw && '\u0000' !in raw) {
        "file_name must be a plain file name without directory separators: $raw"
    }
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty() && trimmed != "." && trimmed != "..") {
        "Invalid export file_name: $raw"
    }
    return trimmed
}

private suspend fun exportWorkspaceStreamToDownloads(
    context: Context,
    fileName: String,
    overwrite: Boolean,
    writeContent: suspend (java.io.OutputStream) -> Unit,
): ExportedDownloadResult = withContext(Dispatchers.IO) {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"

    // 优先在拥有所有文件访问权限（Sui/Root 已开通或用户在系统设置授权）时直接原子写入目标文件，精确可控重名行为
    val canWriteFileDirectly = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Environment.isExternalStorageManager()
    if (canWriteFileDirectly) {
        val downloadsRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val rikkaDir = File(downloadsRoot, "RikkaHub").apply { mkdirs() }
        if (rikkaDir.isDirectory && rikkaDir.canWrite()) {
            val target = resolveNonCollidingFile(rikkaDir, fileName, overwrite)
            val tmpFile = File(rikkaDir, ".export_${UUID.randomUUID()}.tmp")
            try {
                tmpFile.outputStream().use { out -> writeContent(out) }
                if (overwrite && target.exists()) {
                    target.delete()
                }
                if (!tmpFile.renameTo(target)) {
                    tmpFile.copyTo(target, overwrite = overwrite)
                    tmpFile.delete()
                }
            } finally {
                if (tmpFile.exists()) tmpFile.delete()
            }
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mimeType), null)
            return@withContext ExportedDownloadResult(
                finalName = target.name,
                displayPath = "/sdcard/Download/RikkaHub/${target.name}",
            )
        }
    }

    // 无全盘存储权限时（例如纯未授权孤岛设备），在 Android 10+ 走免权限的 MediaStore.Downloads
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val relativeDir = "${Environment.DIRECTORY_DOWNLOADS}/RikkaHub/"
        if (overwrite) {
            runCatching {
                resolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                    arrayOf(relativeDir, fileName),
                )
            }
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Failed to create entry in Download/RikkaHub via MediaStore")
        try {
            val out = resolver.openOutputStream(uri)
                ?: error("Failed to open output stream for Download/RikkaHub/$fileName")
            out.use { writeContent(it) }
            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, publishValues, null, null)
            val resolvedName = runCatching {
                resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull() ?: fileName
            return@withContext ExportedDownloadResult(
                finalName = resolvedName,
                displayPath = "/sdcard/Download/RikkaHub/$resolvedName",
            )
        } catch (e: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    error("Storage permission is required to export files to Download/RikkaHub on Android 9 and below.")
}

private fun resolveNonCollidingFile(dir: File, fileName: String, overwrite: Boolean): File {
    val direct = File(dir, fileName)
    if (overwrite || !direct.exists()) return direct
    val dotIdx = fileName.lastIndexOf('.')
    val stem = if (dotIdx > 0) fileName.substring(0, dotIdx) else fileName
    val suffix = if (dotIdx > 0) fileName.substring(dotIdx) else ""
    return generateSequence(1) { it + 1 }
        .map { File(dir, "$stem ($it)$suffix") }
        .first { !it.exists() }
}

private class BackgroundShell(
    val manager: BackgroundShellManager,
    val conversationId: Uuid,
    val current: () -> Boolean,
)

private fun createShellTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String? = null,
    background: BackgroundShell? = null,
    hostAccess: Boolean = false,
) = Tool(
    name = "workspace_shell",
    description = buildString {
        append(
            "Run a shell command in the assistant's bound workspace Rootfs. The workspace files area is mounted at ${layout.workspaceDir}. "
        )
        append("Use cwd for a path relative to the workspace files root. ")
        if (!defaultCwd.isNullOrBlank()) {
            append("Defaults to '$defaultCwd'. ")
        }
        if (background != null) {
            append(
                "Set run_in_background for long-running commands such as dev servers, watchers or long builds; " +
                    "processes left running with `&` are killed when the command returns. "
            )
        }
        append("Requires Rootfs to be installed and ready.")
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", "Shell command to run")
                })
                put("description", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Clear, concise description of what this command does in active voice, usually 5-10 words, " +
                            "written in the user's language. It is shown to the user in place of the raw command."
                    )
                })
                put("cwd", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        if (!defaultCwd.isNullOrBlank()) {
                            "Working directory relative to the workspace files root. Defaults to '$defaultCwd'."
                        } else {
                            "Working directory relative to the workspace files root. Defaults to root."
                        }
                    )
                })
                put("timeout", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        buildString {
                            append("Command timeout in seconds. Defaults to 30, max $SHELL_TIMEOUT_MAX_SECONDS.")
                            if (background != null) append(" Ignored when running in the background.")
                        }
                    )
                })
                if (background != null) {
                    put("run_in_background", buildJsonObject {
                        put("type", "boolean")
                        put(
                            "description",
                            "Start the command in the background and return a task id immediately instead of waiting for it. " +
                                "You will be notified with its exit code and the last lines of its output when it finishes, so do not poll it. " +
                                "Use workspace_shell_output to check on it earlier and workspace_shell_kill to stop it. Defaults to false."
                        )
                    })
                }
            },
            required = listOf("command"),
        )
    },
    approvalPolicy = {
        workspacePathApproval { shellWorkingDirectory(layout, it.jsonObject.string("cwd") ?: defaultCwd.orEmpty()) }
            ?: confirmation(needsApproval("workspace_shell"))
    },
    execute = {
        val params = it.jsonObject
        val command = params.string("command") ?: error("command is required")
        val cwd = shellWorkingDirectory(layout, params.string("cwd") ?: defaultCwd.orEmpty())
        val runInBackground = params.string("run_in_background")?.toBooleanStrictOrNull() ?: false
        val output = if (runInBackground && background != null) {
            val task = background.manager.start(background.conversationId, workspaceId, command, cwd, hostAccess)
            if (!background.current()) {
                background.manager.kill(background.conversationId, task.id)
                error("Workspace access revoked")
            }
            task.toJson()
        } else {
            val timeoutMillis = params.string("timeout")?.toLongOrNull()
                ?.coerceIn(1L, SHELL_TIMEOUT_MAX_SECONDS)
                ?.times(1_000L)
                ?: WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS
            val result = workspaceRepository.executeCommand(workspaceId, command, cwd, timeoutMillis, hostAccess = hostAccess)
            buildJsonObject {
                put("exitCode", result.exitCode)
                put("stdout", result.stdout)
                put("stderr", result.stderr)
                put("timedOut", result.timedOut)
                if (result.truncated) put("truncated", true)
            }
        }
        listOf(UIMessagePart.Text(output.toString()))
    },
)

internal fun createShellOutputTool(manager: BackgroundShellManager, conversationId: Uuid) = Tool(
    name = "workspace_shell_output",
    description = """
        Read the output of a background command started by workspace_shell with run_in_background.
        Returns the combined stdout and stderr produced since the previous read, the command status,
        and the exit code once it has finished. You are notified automatically when a background command
        finishes, so only use this when you need its output before then, such as checking that a server started.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Task id returned by workspace_shell")
                })
                put("wait", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "Seconds to wait for the command to finish before returning. Defaults to 0 (return immediately), max $SHELL_TIMEOUT_MAX_SECONDS."
                    )
                })
            },
            required = listOf("task_id"),
        )
    },
    execute = {
        val params = it.jsonObject
        val taskId = params.string("task_id") ?: error("task_id is required")
        val waitMillis = (params.string("wait")?.toLongOrNull() ?: 0L)
            .coerceIn(0L, SHELL_TIMEOUT_MAX_SECONDS) * 1_000L
        val result = manager.readOutput(conversationId, taskId, waitMillis)
        listOf(
            UIMessagePart.Text(
                result.task.toJson {
                    put("output", result.output)
                    if (result.skippedBytes > 0) {
                        put("skippedBytes", result.skippedBytes)
                        put("note", "Earlier output was omitted. The full log is at ${result.task.logPath}.")
                    }
                }.toString()
            )
        )
    },
)

private fun createShellKillTool(background: BackgroundShell) = Tool(
    name = "workspace_shell_kill",
    description = "Stop a background command started by workspace_shell with run_in_background, together with every process it started.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Task id returned by workspace_shell")
                })
            },
            required = listOf("task_id"),
        )
    },
    execute = {
        val taskId = it.jsonObject.string("task_id") ?: error("task_id is required")
        val task = background.manager.kill(background.conversationId, taskId)
        listOf(UIMessagePart.Text(task.toJson().toString()))
    },
)

private fun BackgroundShellTask.toJson(extra: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("taskId", id)
    put("status", status.name.lowercase())
    exitCode?.let { put("exitCode", it) }
    put("logPath", logPath)
    extra()
}

private fun kotlinx.serialization.json.JsonObject.string(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

private suspend fun WorkspaceRepository.readTextInRootfs(
    workspaceId: String,
    path: String,
    hostAccess: Boolean,
): String = readRootfsBuffer(workspaceId, path, hostAccess).toString(Charsets.UTF_8.name())

/**
 * 按环境内绝对路径读入内存。路径映射交给工作区后端, 本地工作区由它统一处理
 * /workspace、bind mount 与 Rootfs 内部路径。
 */
private suspend fun WorkspaceRepository.readRootfsBuffer(
    workspaceId: String,
    path: String,
    hostAccess: Boolean,
): ByteArrayOutputStream {
    val size = absoluteFileSize(workspaceId, path, hostAccess)
    require(size <= MAX_READ_FILE_BYTES) {
        "File is too large to read: $path (${size / 1024 / 1024}MB, max ${MAX_READ_FILE_BYTES / 1024 / 1024}MB). Use shell commands like head, tail, or grep to read parts of it."
    }
    return ByteArrayOutputStream(size.toInt()).also { exportAbsoluteFile(workspaceId, path, it, hostAccess) }
}

private suspend fun WorkspaceRepository.readImageInRootfs(
    workspaceId: String,
    path: String,
    hostAccess: Boolean,
): List<UIMessagePart> {
    val bytes = readRootfsBuffer(workspaceId, path, hostAccess).toByteArray()

    val filesManager = getKoin().get<FilesManager>()
    val uris = filesManager.createChatFilesByByteArrays(listOf(bytes))
    return listOf(
        UIMessagePart.Image(url = uris.first().toString()),
        UIMessagePart.Text(
            buildJsonObject {
                put("path", path)
                put("description", "Image file read successfully")
            }.toString()
        ),
    )
}

private fun workspaceFilePath(layout: WorkspaceLayout, args: JsonObject, key: String, writing: Boolean = false): String {
    val path = (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.replace('\\', '/')?.trim()?.takeIf { it.isNotEmpty() } ?: throw ToolFailure("$key is required")
    val normalized = requireNotNull(layout.normalizeToolPath(path)) {
        "Path is outside the accessible workspace mounts: $path"
    }
    if (writing && layout.isReadOnly(normalized)) {
        throw ToolFailure("Path is mounted strictly read-only. Write files inside ${layout.workspaceDir} instead.")
    }
    return normalized
}

internal fun workspaceFileApproval(
    layout: WorkspaceLayout,
    input: JsonElement,
    key: String = "path",
    writing: Boolean = false,
    requiresConfirmation: Boolean,
): Requirement = try {
    val path = workspaceFilePath(layout, input.jsonObject, key, writing)
    confirmation(requiresConfirmation || writing && !layout.isWritable(path))
} catch (e: ToolFailure) {
    Requirement.Reject(e.hint, invalidInput = true)
} catch (_: IllegalArgumentException) {
    Requirement.Reject("Path is outside the accessible workspace mounts")
}

private inline fun workspacePathApproval(validate: () -> Unit): Requirement.Reject? = try {
    validate()
    null
} catch (e: IllegalArgumentException) {
    Requirement.Reject(e.message ?: "Invalid workspace path")
}

private fun shellWorkingDirectory(layout: WorkspaceLayout, input: String): String {
    val root = layout.workspaceDir.trimEnd('/')
    val cwd = input.replace('\\', '/').trim()
    val fullPath = if (cwd.startsWith('/')) cwd else "$root/$cwd"
    val normalized = layout.normalizeToolPath(fullPath)
    require(normalized != null && (normalized == root || normalized.startsWith("$root/"))) {
        "Working directory is outside the workspace: $input"
    }
    return normalized.removePrefix(root).trimStart('/')
}

private fun confirmation(required: Boolean): Requirement = if (required) Requirement.Confirm else Requirement.Allow

private fun JsonObjectBuilder.putPathProperty(layout: WorkspaceLayout, required: Boolean) {
    put("path", buildJsonObject {
        put("type", "string")
        put(
            "description",
            if (required) {
                "Absolute path inside Rootfs. Use ${layout.workspaceDir} for the workspace files area."
            } else {
                "Optional absolute path inside Rootfs. Use ${layout.workspaceDir} for the workspace files area."
            }
        )
    })
}

private fun WorkspaceFileEntry.toJson() = buildJsonObject {
    put("path", path)
    put("name", name)
    put("isDirectory", isDirectory)
    put("sizeBytes", sizeBytes)
    put("updatedAt", updatedAt)
}
