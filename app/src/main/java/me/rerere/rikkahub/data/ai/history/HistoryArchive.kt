package me.rerere.rikkahub.data.ai.history

import android.util.Log
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

private const val TAG = "HistoryArchive"
private const val MAX_TOOL_OUTPUT_CHARS = 32 * 1024
private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024

// 搜索结果的体积由用户设置的结果数决定，且结果列表 UI 与引用跳转都依赖完整的 JSON 结构，不参与截断
private val TOOLS_WITHOUT_OUTPUT_TRUNCATION = setOf("search_web", "conversation_history", "ask_user")

/** Owns output retention independently of which tool produced it. */
internal class HistoryArchive(
    private val toolOutputStore: ToolOutputStore,
    private val conversationId: Uuid,
) {
    fun wrap(tool: Tool): Tool {
        if (tool.name in TOOLS_WITHOUT_OUTPUT_TRUNCATION) return tool
        val execute = tool.execute
        return tool.copy(execute = { truncateOutput(execute(it)) })
    }

    private suspend fun truncateOutput(
        output: List<UIMessagePart>,
    ): List<UIMessagePart> {
        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val totalChars = textParts.sumOf { it.text.length }
        if (totalChars <= MAX_TOOL_OUTPUT_CHARS) return output

        val fullText = textParts.joinToString("\n") { it.text }
        val archive = try {
            toolOutputStore.write(conversationId, fullText)
        } catch (error: java.io.IOException) {
            // The tool already ran. A storage failure must not turn a successful operation into a retry.
            Log.w(TAG, "Cannot archive tool output; retaining original", error)
            return output
        }
        Log.i(TAG, "truncateOutput: saved $totalChars chars to ${archive.archiveId}")
        return listOf(
            UIMessagePart.Text(
                text = buildString {
                    appendLine("[Tool output truncated: $totalChars characters total]")
                    appendLine("History ref: history://archive/${archive.archiveId}")
                    appendLine("Use conversation_history to read the previous result without re-running the tool")
                    appendLine()
                    append(fullText.take(TOOL_OUTPUT_PREVIEW_CHARS))
                },
                metadata = JsonObject(archive.metadata + ("execution_facts" to JsonPrimitive(
                    structuredFacts(fullText).ifBlank { "status=unknown" },
                ))),
            )
        ) + output.filter { it !is UIMessagePart.Text }
    }
}
