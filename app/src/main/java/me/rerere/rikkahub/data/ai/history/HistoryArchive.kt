package me.rerere.rikkahub.data.ai.history

import java.io.IOException
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.ANDROID_SHELL_TOOL_NAME
import me.rerere.rikkahub.hostshell.HostShellResult
import me.rerere.rikkahub.utils.JsonInstant

internal const val MAX_TOOL_OUTPUT_CHARS = 32 * 1024
private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024
private const val SHELL_INLINE_STDOUT_CHARS = 16 * 1024
private const val SHELL_STDERR_PREVIEW_CHARS = 1024
private val logger = Logger.getLogger("HistoryArchive")

// These tools need structured results. android_shell calls retainShellResult below before the generic wrapper.
private val TOOLS_WITHOUT_GENERIC_TRUNCATION = setOf("search_web", "conversation_history", "ask_user", ANDROID_SHELL_TOOL_NAME)

/** Owns output retention independently of the executor. All archive refs use the same store and metadata. */
internal class HistoryArchive(
    private val toolOutputStore: ToolOutputStore,
    private val conversationId: Uuid,
) {
    fun wrap(tool: Tool): Tool {
        if (tool.name in TOOLS_WITHOUT_GENERIC_TRUNCATION) return tool
        val execute = tool.execute
        return tool.copy(execute = { truncateOutput(tool.name, execute(it)) })
    }

    /** Keep exit status and both bounded output previews available to the JSON tool card. */
    suspend fun retainShellResult(result: HostShellResult): UIMessagePart.Text {
        val stdout = result.stdout
        val stderr = result.stderr
        val full = shellJson(result, stdout, stderr)
        if (stdout.length <= SHELL_INLINE_STDOUT_CHARS && full.length <= MAX_TOOL_OUTPUT_CHARS) {
            return UIMessagePart.Text(full)
        }
        return retain(full, { "exitCode=${result.exitCode}; timedOut=${result.timedOut}" }) { archive ->
            shellJson(result, stdout.take(TOOL_OUTPUT_PREVIEW_CHARS), stderr.take(SHELL_STDERR_PREVIEW_CHARS), archive)
        }
    }

    private suspend fun truncateOutput(name: String, output: List<UIMessagePart>): List<UIMessagePart> {
        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val totalChars = textParts.sumOf { it.text.length }
        if (totalChars <= MAX_TOOL_OUTPUT_CHARS) return output

        val fullText = textParts.joinToString("\n") { it.text }
        // Only foreground workspace_shell has both streams. Background task responses use a different schema.
        val shell = if (name == "workspace_shell" && output.size == 1) {
            runCatching { JsonInstant.parseToJsonElement(fullText) as? JsonObject }.getOrNull()
                ?.takeIf { it["stdout"] is JsonPrimitive && it["stderr"] is JsonPrimitive && "exitCode" in it }
        } else null
        val preview = retain(fullText, { structuredFacts(fullText) }) { archive ->
            if (shell != null) return@retain shell.preview(archive).toString()
            buildString {
                appendLine("[Tool output truncated: $totalChars characters total]")
                appendLine("History ref: history://archive/${archive.archiveId}")
                appendLine("Use conversation_history to read the previous result without re-running the tool")
                appendLine()
                append(fullText.headTail(TOOL_OUTPUT_PREVIEW_CHARS))
            }
        }
        return if (preview.metadata == null) output else listOf(preview) + output.filter { it !is UIMessagePart.Text }
    }

    private suspend fun retain(
        fullText: String,
        facts: () -> String,
        preview: (ToolOutputArchive) -> String,
    ): UIMessagePart.Text {
        val archive = try {
            toolOutputStore.write(conversationId, fullText)
        } catch (error: IOException) {
            // The tool already ran. Keep the result if storage fails; never rerun the executor.
            logger.log(Level.WARNING, "Cannot archive tool output; retaining original", error)
            return UIMessagePart.Text(fullText)
        }
        return UIMessagePart.Text(
            text = preview(archive),
            metadata = JsonObject(archive.metadata + ("execution_facts" to JsonPrimitive(facts().ifBlank { "status=unknown" }))),
        )
    }
}

// Keep the omission marker inside the character budget. Never split a UTF-16 surrogate pair.
private fun String.headTail(limit: Int): String {
    if (length <= limit) return this
    val marker = "\n[... omitted ...]\n"
    val available = limit - marker.length
    var start = available / 2
    var end = length - (available - start)
    if (this[start].isLowSurrogate()) start--
    if (this[end].isLowSurrogate()) end++
    return take(start) + marker + substring(end)
}

private fun JsonObject.preview(archive: ToolOutputArchive): JsonObject {
    val stdout = getValue("stdout").jsonPrimitive.contentOrNull.orEmpty()
    val stderr = getValue("stderr").jsonPrimitive.contentOrNull.orEmpty()
    // Reserve a quarter for stderr; either stream can use the other's unspent allowance.
    val outLimit = minOf(stdout.length, TOOL_OUTPUT_PREVIEW_CHARS - minOf(stderr.length, SHELL_STDERR_PREVIEW_CHARS))
    return buildJsonObject {
        this@preview.forEach { (key, value) -> put(key, value) }
        put("stdout", stdout.headTail(outLimit))
        put("stderr", stderr.headTail(TOOL_OUTPUT_PREVIEW_CHARS - outLimit))
        putArchiveRef(archive)
    }
}

private fun JsonObjectBuilder.putArchiveRef(archive: ToolOutputArchive) {
    put("archiveRef", "history://archive/${archive.archiveId}")
    put("archiveNote", "stdout/stderr previews. Read the full captured result with conversation_history using archiveRef.")
}

private fun shellJson(
    result: HostShellResult,
    stdout: String,
    stderr: String,
    archive: ToolOutputArchive? = null,
): String = buildJsonObject {
    put("exitCode", result.exitCode)
    put("identity", result.effectiveIdentity)
    put("stdout", stdout)
    put("stderr", stderr)
    put("timedOut", result.timedOut)
    if (result.truncated) put("truncated", true) // executor capture limit, independent of preview truncation
    if (archive != null) putArchiveRef(archive)
}.toString()
