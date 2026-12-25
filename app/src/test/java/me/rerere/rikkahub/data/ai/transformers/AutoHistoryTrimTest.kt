package me.rerere.rikkahub.data.ai.transformers

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.isHistoryTrimmed
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.manualTrim
import me.rerere.rikkahub.data.ai.context.trimPreview
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoHistoryTrimTest {
    private val state = ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 2))

    private fun toolMessage(
        vararg sizes: Int,
        prefix: String = "call",
        stepIndices: List<Int?>? = null,
    ): UIMessage = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = sizes.mapIndexed { index, size ->
            UIMessagePart.Tool(
                toolCallId = "$prefix-$index",
                toolName = "workspace_read_file",
                input = """{"path":"/workspace/File$index.kt"}""",
                output = listOf(UIMessagePart.Text("x".repeat(size))),
                stepIndex = stepIndices?.get(index),
            )
        },
    )

    @Test
    fun `keeps the most recent tool steps and trims the rest`() = runTest {
        val message = toolMessage(4096, 4096, 4096, 4096, 4096, stepIndices = (1..5).toList())
        val history = ContextHistory(listOf(message), state)
        val plan = history.trimPreview(null).steps
        assertEquals(3, plan.size)
        assertEquals(listOf("call-0", "call-1", "call-2"), plan.map { it.toolCallId })
        assertTrue(plan.sumOf { it.savedBytes } > 0)

        val trimmed = history.manualTrim(null, 0).active.single()
        val tools = trimmed.parts.filterIsInstance<UIMessagePart.Tool>()
        assertTrue(tools[0].isHistoryTrimmed())
        assertTrue(tools[1].isHistoryTrimmed())
        assertTrue(tools[2].isHistoryTrimmed())
        assertFalse(tools[3].isHistoryTrimmed())
        assertFalse(tools[4].isHistoryTrimmed())
        // 本地原始输出保留，界面预览与引用不受影响
        assertEquals(4096L, (tools[0].output.single() as UIMessagePart.Text).text.length.toLong())
    }

    @Test
    fun `groups multiple tool outputs from the same Agent step`() = runTest {
        val message = toolMessage(
            4096, 4096, 4096, 4096,
            stepIndices = listOf(1, 1, 2, 3),
        )
        val history = ContextHistory(listOf(message), state)
        val plan = history.trimPreview(null).steps

        // keepRecentSteps=2 保留 step 2 和 3；step 1 中的两个工具结果一起裁剪。
        assertEquals(listOf("call-0", "call-1"), plan.map { it.toolCallId })
        val trimmed = history.manualTrim(null, 0).active.single()
        val tools = trimmed.parts.filterIsInstance<UIMessagePart.Tool>()
        assertTrue(tools[0].isHistoryTrimmed())
        assertTrue(tools[1].isHistoryTrimmed())
        assertFalse(tools[2].isHistoryTrimmed())
        assertFalse(tools[3].isHistoryTrimmed())
    }

    @Test
    fun `a repeated preparation does not trim another group unless a new step arrived`() = runTest {
        val before = ContextHistory(listOf(toolMessage(4096, 4096, 4096, stepIndices = listOf(1, 2, 3))), state)
        val next = before.manualTrim(null, 0)
        assertEquals(1, next.state.trimmed.size)
        assertTrue(next.trimPreview(null).steps.all { it.trimmed })
    }

    @Test
    fun `side effect tools use a neutral placeholder`() = runTest {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call-shell",
                    toolName = "workspace_shell",
                    input = """{"command":"git commit -m wip"}""",
                    output = listOf(UIMessagePart.Text("y".repeat(4096))),
                ),
                UIMessagePart.Tool(
                    toolCallId = "call-read",
                    toolName = "workspace_read_file",
                    input = """{"path":"/workspace/App.kt"}""",
                    output = listOf(UIMessagePart.Text("z".repeat(4096))),
                ),
            ),
        )
        val trimmed = ContextHistory(listOf(message), ConversationContext()).manualTrim(null, 0).active.single()
        val transformed = applyHistoryTrim(listOf(trimmed)).single()

        val shellText = (transformed.parts[0] as UIMessagePart.Tool)
            .output.single().let { it as UIMessagePart.Text }.text
        val readText = (transformed.parts[1] as UIMessagePart.Tool)
            .output.single().let { it as UIMessagePart.Text }.text

        // Both markers are receipts. Recovery guidance belongs in the tool description, not every result.
        assertTrue(shellText.contains(historyRef(message.id, message.parts[0])))
        assertTrue(readText.contains(historyRef(message.id, message.parts[1])))
        for (marker in listOf(shellText, readText)) {
            assertFalse(marker.contains("重新执行") || marker.contains("conversation_history"))
            assertTrue(marker.contains("status=unknown"))
        }
    }
}
