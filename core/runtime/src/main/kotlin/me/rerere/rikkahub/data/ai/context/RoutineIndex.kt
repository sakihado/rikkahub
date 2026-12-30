package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.ui.ToolOutputArchiveMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.ToolText
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.projectParts
import me.rerere.ai.util.canTrimClientTool
import me.rerere.rikkahub.data.model.CoveredSlice
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

/** Only complete, adjacent, read-only responses share a locator. The lookup table is
 * derived from the currently authorized originals, never stored in the model prompt. */
class RoutineIndex internal constructor(val slices: List<CoveredSlice>, val ref: String) {
    val count = slices.sumOf { it.parts.size }
    val first = slices.first().messageId
    val text = "[Historical: $count reads/queries. If available: conversation_history search(stage=$ref)]"
    fun marker(row: UIMessage): UIMessage {
        require(row.id == first)
        return row.projectParts(listOf(UIMessagePart.Text(text, toolText = ToolText.Index).from(ProjectedText.REFERENCE))) { null }
    }
}

private val readers = setOf("workspace_read_file", "workspace_list_files", "workspace_search", "conversation_read")

// A successful invocation is not proof that its result reports success. Restrict this
// lossier representation to known readers and affirmative result shapes, not tool naming
// conventions or the absence of a known side effect. Never open an archive for planning.
private fun UIMessagePart.Tool.routineResult(): Boolean {
    if (toolName !in readers || !canTrimClientTool() || followingPartCount != 0) return false
    val text = output.singleOrNull() as? UIMessagePart.Text ?: return false
    val archive = text.metadataAs<ToolOutputArchiveMetadata>()
    if (archive?.archiveId != null) {
        // conversation_read archives a JSON list or throws; the preview isn't parseable JSON.
        return toolName == "conversation_read" && !archive.archiveId.isNullOrBlank() &&
            (archive.totalChars ?: 0) > 0 && (archive.totalBytes ?: 0) > 0
    }
    val result = runCatching { JsonInstant.parseToJsonElement(text.text) as? JsonObject }.getOrNull() ?: return false
    if ("error" in result || result["success"] == JsonPrimitive(false) || "status" in result) return false
    fun number(key: String) = (result[key] as? JsonPrimitive)?.intOrNull
    return when (toolName) {
        "workspace_read_file" -> (result["path"] as? JsonPrimitive)?.isString == true &&
            (result["text"] as? JsonPrimitive)?.isString == true && number("startLine") != null && number("endLine") != null
        "workspace_list_files", "workspace_search" -> result["results"] is JsonArray &&
            (result["truncated"] as? JsonPrimitive)?.booleanOrNull != null
        "conversation_read" -> result["messages"] is JsonArray && number("total") != null
        else -> false
    }
}

/** Use the uncollapsed path, including gaps: a supplement, notice, other candidate,
 * missing response, or protected sibling always ends a run, even with identical IDs. */
fun List<UIMessage>.routineIndexes(allowed: (Uuid, Int) -> Boolean): List<RoutineIndex> = buildList {
    val run = mutableListOf<UIMessage>()
    fun flush() {
        if (run.sumOf { it.parts.size } >= 2) {
            val identity = buildString {
                for (row in run) append(row.id).append(':').append(row.version()).append(';')
            }
            add(RoutineIndex(run.map { CoveredSlice(it.id, it.parts.indices.toList()) }, "g:${fingerprint(identity).take(20)}"))
        }
        run.clear()
    }
    for (row in this@routineIndexes) {
        val site = row.originalSite
        val prior = run.lastOrNull()
        if (prior != null && (site?.candidateId != prior.originalSite?.candidateId ||
                site?.replayGroup != prior.originalSite?.replayGroup || row.stepCount != (prior.stepCount ?: 0) + 1)) flush()
        if (site?.stepId == null || row.parts.isEmpty() || !row.parts.indices.all { i ->
                val call = row.parts[i] as? UIMessagePart.Tool
                call != null && i in site.successfulCalls && allowed(row.id, i) && call.routineResult()
            }) flush() else run.add(row)
    }
    flush()
}
