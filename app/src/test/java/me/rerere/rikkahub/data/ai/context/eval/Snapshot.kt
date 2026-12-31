package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolFailure
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.core.beforeToolEffect
import me.rerere.rikkahub.data.ai.tools.createEditFileTool
import me.rerere.rikkahub.data.ai.tools.workspaceDiscoveryTools
import me.rerere.rikkahub.data.ai.tools.workspaceEdits
import me.rerere.workspace.DiscoveryHit
import me.rerere.workspace.DiscoveryPage
import me.rerere.workspace.WorkspaceDiscovery
import me.rerere.workspace.WorkspaceLayout
import java.security.MessageDigest

internal const val SNAPSHOT = "e4f24b4f167734af3b3ac70402c979a9cdb1666f17832eb677db8e321a974c68"
internal const val LIST = "workspace_list_files"
internal const val SEARCH = "workspace_search"
internal const val EDIT = "workspace_edit_file"

/** Only this fixed public inventory is ever copied into a Desk. Paths never reach a filesystem API. */
internal class Snapshot(val originals: Map<String, String>, val writable: Set<String>) {
    companion object {
        fun load(bytes: ByteArray): Snapshot {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            require(digest == SNAPSHOT)
            val data = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            return Snapshot(data.getValue("files").jsonObject.mapValues { it.value.jsonPrimitive.content },
                data.getValue("writable").jsonArray.map { it.jsonPrimitive.content }.toSet())
        }
    }

    fun changes(desk: Desk) = buildJsonObject {
        check(desk.files.keys == originals.keys)
        for ((key, text) in desk.files) if (text != originals[key]) {
            check(key in writable)
            put(key, text)
        }
    }
}

internal fun Desk.sourceTools(layout: WorkspaceLayout): List<Tool> {
    val edit = createEditFileTool(layout, { false }, { files.getValue(it) }) { path, text -> save(path, text, true) }
    return listOf(edit.copy(description = edit.description + " Use unique matches only; replace_all is disabled.",
        execute = { input ->
            // No unbounded replacement fan-out. Actual matching, diff and atomic write are the app tool.
            beforeToolEffect("Use 1–64 local edits and unique matches; replace_all is disabled") {
                val edits = input.jsonObject.workspaceEdits()
                require(edits.size <= 64 && edits.none { it.replaceAll })
            }
            edit.execute(input)
        })) + workspaceDiscoveryTools(false, ::discover).map { tool ->
        if (tool.name != SEARCH) tool else tool.copy(execute = { args ->
            val output = tool.execute(args)
            val page = Json.parseToJsonElement((output.single() as UIMessagePart.Text).text).jsonObject
            if (page.getValue("results").jsonArray.isNotEmpty() || page.string("truncated") == "true") output
            else {
                // Only an exhaustive empty result needs clarification. Use the same literal filename filter.
                val prefix = args.jsonObject.string("path").ifEmpty { "/workspace" }.trimEnd('/') + "/"
                val name = args.jsonObject.string("name")
                val scanned = files.keys.count { it.startsWith(prefix) && matchesName(it, name) }
                val hint = if (scanned == 0) "No filename matched. Use a literal name substring, not a glob, or omit name."
                    else "No literal match in this snapshot. Try a shorter substring, not regex, or ignore_case."
                val explained = JsonObject(page + mapOf("searchedFiles" to JsonPrimitive(scanned), "hint" to JsonPrimitive(hint)))
                listOf(UIMessagePart.Text(explained.toString()))
            }
        })
    }
}

private fun matchesName(path: String, name: String) = path.substringAfterLast('/').contains(name, ignoreCase = true)

private fun Desk.discover(request: WorkspaceDiscovery): DiscoveryPage {
    request.validate()
    val prefix = request.path.trimEnd('/') + "/"
    if (prefix.removeSuffix("/") in files) {
        invalidScope(file = true)
        throw ToolFailure("path is a file. Use its parent directory as path and the filename as name.")
    }
    if (files.keys.none { it.startsWith(prefix) }) {
        invalidScope(file = false)
        throw ToolFailure("No such directory in the snapshot. List /workspace or omit path.")
    }
    val query = request.query
    val hits = mutableListOf<DiscoveryHit>()
    val listed = mutableSetOf<String>()
    fun matches(path: String) = matchesName(path, request.name)
    for ((path, text) in files) {
        if (!path.startsWith(prefix)) continue
        if (query == null) {
            var at = path.indexOf('/', prefix.length)
            while (at >= 0) {
                val dir = path.substring(0, at)
                if (listed.add(dir) && matches(dir)) hits += DiscoveryHit(dir, true)
                if (!request.recursive) break
                at = path.indexOf('/', at + 1)
            }
            if (at < 0 && matches(path)) hits += DiscoveryHit(path, false)
        } else if (matches(path)) {
            for ((i, line) in text.lineSequence().withIndex()) {
                val pos = line.indexOf(query, ignoreCase = request.ignoreCase)
                if (pos < 0) continue
                hits += DiscoveryHit(path, false, i + 1, line.drop((pos - 80).coerceAtLeast(0)).take(420))
                if (hits.size > request.limit) break
            }
        }
        if (hits.size > request.limit) break
    }
    return DiscoveryPage(hits.take(request.limit), 0, hits.size > request.limit)
}
