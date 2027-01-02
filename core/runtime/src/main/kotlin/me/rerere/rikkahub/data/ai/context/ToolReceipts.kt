package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.ui.ToolOutputArchiveMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.util.canTrimClientTool
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

data class SourceFile(val origin: String, val path: String)

// Older originals can identify repeated reads under one binding, not a read and
// a different operation. Never assign an old call today's workspace by path.
fun UIMessagePart.Tool.sourceFile(path: String, key: Pair<Uuid, Int>): SourceFile {
    val origin = materialSource?.takeIf { it.isNotBlank() }?.let { "material:$it" }
        ?: executionScope?.takeIf { it.isNotBlank() }?.let { "legacy:$toolName:$it" }
        ?: "unbound:$key"
    return SourceFile(origin, path)
}

data class Page(val source: SourceFile, val start: Int, val end: Int)

private fun String.jsonObjectOrNull() = runCatching { JsonInstant.parseToJsonElement(this) as? JsonObject }.getOrNull()
fun UIMessagePart.Tool.requestedPath() = input.jsonObjectOrNull()?.absolutePath()
private fun JsonObject.absolutePath() = (get("path") as? JsonPrimitive)?.takeIf { it.isString && it.content.startsWith('/') }?.content

private fun UIMessagePart.Tool.receipt(): JsonObject? {
    if (!canTrimClientTool()) return null
    val text = output.singleOrNull() as? UIMessagePart.Text ?: return null
    if (text.metadataAs<ToolOutputArchiveMetadata>()?.archiveId != null) return null
    val result = text.text.jsonObjectOrNull() ?: return null
    return result.takeUnless { "error" in it || (it["success"] as? JsonPrimitive)?.booleanOrNull == false }
}

// Prefer the actual result path. Older success-only receipts have just the input path.
fun UIMessagePart.Tool.changedPath(): String? {
    val result = receipt() ?: return null
    // A no-op, failure or incomplete receipt is not a new version. A supplied
    // result path must be usable; never silently rebind it to a different input.
    if ("status" in result && result["status"] != JsonPrimitive("success")) return null
    if ("replacements" in result && ((result["replacements"] as? JsonPrimitive)?.intOrNull ?: 0) <= 0) return null
    if (result["success"] == JsonPrimitive(true) && "path" !in result) return input.jsonObjectOrNull()?.absolutePath()
    val size = (result["sizeBytes"] as? JsonPrimitive)?.longOrNull
    return result.absolutePath()?.takeIf { result["success"] == JsonPrimitive(true) || size != null && size >= 0 }
}

// A digest distinguishes observations of this exact range. The body is never an object identifier.
fun UIMessagePart.Tool.readPage(key: Pair<Uuid, Int>): Pair<Page, String>? {
    val range = receipt()?.readRange() ?: return null
    val total = range.total ?: return null
    if (range.start !in 1..range.end || range.end > total || range.more != (range.end < total)) return null
    return Page(sourceFile(range.path, key), range.start, range.end) to fingerprint("$total:${range.text}")
}

// Indexing needs a confirmed range, not the stronger continuity proof required to compare pages.
private class Range(val path: String, val start: Int, val end: Int, val total: Int?, val more: Boolean?, val text: String)

private fun JsonObject.readRange(): Range? {
    val obj = this
    fun field(name: String) = obj[name] as? JsonPrimitive
    val path = obj.absolutePath() ?: return null
    val start = field("startLine")?.intOrNull ?: return null
    val end = field("endLine")?.intOrNull ?: return null
    val total = field("totalLines")?.intOrNull
    val text = field("text")?.takeIf { it.isString }?.content ?: return null
    return Range(path, start, end, total, field("hasMore")?.booleanOrNull, text)
}

private val readers = setOf("workspace_read_file", "workspace_list_files", "workspace_search", "conversation_read")

// A successful invocation is not proof that its result reports success. Restrict this
// lossier representation to known readers and affirmative result shapes, not tool naming
// conventions or the absence of a known side effect. Never open an archive for planning.
internal fun UIMessagePart.Tool.routineResult(): Boolean {
    if (toolName !in readers || !canTrimClientTool() || followingPartCount != 0) return false
    val text = output.singleOrNull() as? UIMessagePart.Text ?: return false
    val archive = text.metadataAs<ToolOutputArchiveMetadata>()
    if (archive?.archiveId != null) {
        // conversation_read archives a JSON list or throws; the preview isn't parseable JSON.
        return toolName == "conversation_read" && !archive.archiveId.isNullOrBlank() &&
            (archive.totalChars ?: 0) > 0 && (archive.totalBytes ?: 0) > 0
    }
    val result = receipt() ?: return false
    if ("status" in result) return false
    fun number(key: String) = (result[key] as? JsonPrimitive)?.intOrNull
    return when (toolName) {
        "workspace_read_file" -> result.readRange() != null
        "workspace_list_files", "workspace_search" -> result["results"] is JsonArray &&
            (result["truncated"] as? JsonPrimitive)?.booleanOrNull != null
        "conversation_read" -> result["messages"] is JsonArray && number("total") != null
        else -> false
    }
}
