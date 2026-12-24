package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.ApprovalGate.Requirement
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolField
import me.rerere.ai.core.typedTool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.MAX_TOOL_OUTPUT_CHARS
import me.rerere.workspace.DiscoveryPage
import me.rerere.workspace.WorkspaceDiscovery
import me.rerere.workspace.WorkspaceManager

@Serializable
private data class ListArgs(
    val path: String = WorkspaceManager.ROOTFS_WORKSPACE_DIR,
    val name: String = "",
    val recursive: Boolean = false,
    val limit: Int = 50,
) {
    fun request() = WorkspaceDiscovery(path, recursive, name, limit)
}

@Serializable
private data class SearchArgs(
    val query: String,
    val path: String = WorkspaceManager.ROOTFS_WORKSPACE_DIR,
    val name: String = "",
    @SerialName("ignore_case") val ignoreCase: Boolean = false,
    val limit: Int = 30,
) {
    fun request() = WorkspaceDiscovery(path, true, name, limit, query, ignoreCase)
}

internal fun workspaceDiscoveryTools(
    confirmRead: Boolean,
    discover: suspend (WorkspaceDiscovery) -> DiscoveryPage,
): List<Tool> {
    fun policy(request: WorkspaceDiscovery): Requirement = try {
        request.validate()
        if (confirmRead) Requirement.Confirm else Requirement.Allow
    } catch (e: IllegalArgumentException) {
        Requirement.Reject(e.message ?: "Invalid discovery request")
    }

    val scope = "Only local /workspace; skips links, mounts and common generated directories. " +
        "If truncated, narrow path or name."
    val path = ToolField("Absolute directory in /workspace (default /workspace).")
    val name = ToolField("Optional case-insensitive literal filename substring, e.g. .kt; not a glob.")
    return listOf(
        typedTool(
            name = "workspace_list_files",
            description = "List files and directories or find names without a shell. $scope",
            serializer = ListArgs.serializer(),
            fields = mapOf(
                "path" to path,
                "name" to name,
                "recursive" to ToolField("Include subdirectories recursively (default false)."),
                "limit" to ToolField("Maximum entries (default 50).", 1..100),
            ),
            isReadOnly = true,
            approvalPolicy = { policy(it.request()) },
        ) { discover(it.request()).output() },
        typedTool(
            name = "workspace_search",
            description = "Search UTF-8 files up to 512 KiB recursively. Returns paths, 1-based line numbers and snippets. $scope",
            serializer = SearchArgs.serializer(),
            fields = mapOf(
                "query" to ToolField("Single-line literal text (1–256 characters), not a regex."),
                "path" to path,
                "name" to name,
                "ignore_case" to ToolField("Ignore case in text matching (default false)."),
                "limit" to ToolField("Maximum matching lines (default 30).", 1..100),
            ),
            isReadOnly = true,
            approvalPolicy = { policy(it.request()) },
        ) { discover(it.request()).output() },
    ).map { it.copy(parallelRead = { true }) }
}

// Reserve room for the envelope, so HistoryArchive never cuts a JSON object in the middle.
private fun DiscoveryPage.output(): List<UIMessagePart> {
    val items = mutableListOf<JsonObject>()
    var remaining = MAX_TOOL_OUTPUT_CHARS - 256
    for (hit in hits) {
        val item = buildJsonObject {
            put("path", hit.path)
            if (hit.line == null) put("directory", hit.directory)
            hit.line?.let { put("line", it) }
            hit.snippet?.let { put("snippet", it) }
        }
        remaining -= item.toString().toByteArray().size + 1
        if (remaining < 0) break
        items += item
    }
    val output = buildJsonObject {
        put("results", JsonArray(items))
        put("skipped", skipped)
        put("truncated", truncated || items.size < hits.size)
    }
    return listOf(UIMessagePart.Text(output.toString()))
}
