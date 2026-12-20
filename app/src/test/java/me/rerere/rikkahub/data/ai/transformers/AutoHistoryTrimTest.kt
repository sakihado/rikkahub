package me.rerere.rikkahub.data.ai.transformers

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.inspectHistoryTrim
import me.rerere.ai.util.isHistoryTrimmed
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.manualTrim
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.ai.context.ContextPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoHistoryTrimTest {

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
    fun `keeps the most recent legacy tool results and trims the rest`() = runTest {
        val message = toolMessage(4096, 4096, 4096, 4096, 4096)
        val stats = listOf(message).inspectHistoryTrim(provider = null)

        val plan = ContextPlanner.trim(stats, 2)
        assertEquals(3, plan.size)
        assertEquals(listOf("call-0", "call-1", "call-2"), plan.map { it.toolCallId })
        assertTrue(plan.sumOf { it.savedBytes } > 0)

        val trimmed = ContextHistory(listOf(message), ConversationContext()).trimmed(plan).active.single()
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
        val stats = listOf(message).inspectHistoryTrim(provider = null)

        val plan = ContextPlanner.trim(stats, 2)

        // keepRecentSteps=2 保留 step 2 和 3；step 1 中的两个工具结果一起裁剪。
        assertEquals(listOf("call-0", "call-1"), plan.map { it.toolCallId })
        val trimmed = ContextHistory(listOf(message), ConversationContext()).trimmed(plan).active.single()
        val tools = trimmed.parts.filterIsInstance<UIMessagePart.Tool>()
        assertTrue(tools[0].isHistoryTrimmed())
        assertTrue(tools[1].isHistoryTrimmed())
        assertFalse(tools[2].isHistoryTrimmed())
        assertFalse(tools[3].isHistoryTrimmed())
    }

    @Test
    fun `a repeated preparation does not trim another group unless a new step arrived`() = runTest {
        val before = ContextHistory(listOf(toolMessage(4096, 4096, 4096)), ConversationContext())
        val next = before.trimmed(ContextPlanner.trim(before.active.inspectHistoryTrim(null), 2))
        assertEquals(1, next.state.trimmed.size)
        assertTrue(ContextPlanner.trim(next.active.inspectHistoryTrim(null), 2).isEmpty())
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

        // 有副作用的命令不能被提示“重新调用”，只读工具才允许
        assertFalse(shellText.contains("重新执行"))
        assertTrue(shellText.contains("conversation_history"))
        assertTrue(readText.contains("conversation_history"))
        assertTrue(readText.contains("history://message/"))
    }
}
