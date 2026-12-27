package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.executionState
import me.rerere.rikkahub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkahub.utils.JsonInstant

private const val CHART_DISPLAY_TOOL_NAME = "chart_display"

/**
 * 思考步骤类型，用于分组 Reasoning、客户端 Tool、ServerTool 和 Notice
 */
sealed interface ThinkingStep {
    /** 在原消息中的位置，不能用过滤后的步骤序号替代。 */
    val index: Int

    data class ReasoningStep(
        val reasoning: UIMessagePart.Reasoning,
        override val index: Int,
    ) : ThinkingStep

    data class ToolStep(
        val tool: UIMessagePart.Tool,
        override val index: Int,
    ) : ThinkingStep

    data class ServerToolStep(
        val tool: UIMessagePart.ServerTool,
        override val index: Int,
    ) : ThinkingStep

    data class NoticeStep(
        val notice: UIMessagePart.Notice,
        override val index: Int,
    ) : ThinkingStep
}

/**
 * 消息部分块类型，用于保持渲染顺序
 */
internal sealed interface MessagePartBlock {
    val firstPart: Int get() = when (this) {
        is ThinkingBlock -> steps.first().index
        is ContentBlock -> index
        is ChartBlock -> index
    }

    data class ThinkingBlock(val steps: List<ThinkingStep>) : MessagePartBlock {
        // 从首个待审批步骤起全部露出；折叠不能让对话卡在不可见的决定上。
        fun collapsedVisibleCount(style: ChainOfThoughtStyle): Int {
            val pending = steps.indexOfFirst { it is ThinkingStep.ToolStep && it.tool.isPending }
            val required = if (pending < 0) 0 else steps.size - pending
            val normal = when (style) {
                ChainOfThoughtStyle.CARD -> 2
                ChainOfThoughtStyle.TEXT -> if (steps.size == 1) 1 else 0
            }
            return maxOf(required, normal).coerceAtMost(steps.size)
        }
    }

    data class ContentBlock(val part: UIMessagePart, val index: Int) : MessagePartBlock

    /** 成功执行的 chart_display 工具调用, 在正文中以图表卡片展示 */
    data class ChartBlock(val tool: UIMessagePart.Tool, val index: Int) : MessagePartBlock
}

/**
 * 将 parts 分组成 ThinkingBlock 和 ContentBlock
 * 连续的 Reasoning、客户端 Tool、ServerTool 和 Notice 会被分组到一个 ThinkingBlock 中
 * 成功执行的 chart_display 原地替换为 ChartBlock (会切断所在的 ThinkingBlock);
 * 生成中或失败的调用仍作为普通 ToolStep 展示
 */
internal fun List<UIMessagePart>.groupMessageParts(
    includeNotices: Boolean = true,
    includeReasoning: Boolean = true,
    breaks: Set<Int> = emptySet(),
): List<MessagePartBlock> {
    val result = mutableListOf<MessagePartBlock>()
    var currentThinkingSteps = mutableListOf<ThinkingStep>()

    fun flushThinkingSteps() {
        if (currentThinkingSteps.isNotEmpty()) {
            result.add(MessagePartBlock.ThinkingBlock(currentThinkingSteps.toList()))
            currentThinkingSteps = mutableListOf()
        }
    }

    forEachIndexed { index, part ->
        if (index in breaks) flushThinkingSteps()
        when (part) {
            is UIMessagePart.Reasoning -> {
                if (includeReasoning && (part.reasoning.isNotBlank() || part.finishedAt == null)) {
                    currentThinkingSteps.add(ThinkingStep.ReasoningStep(part, index))
                }
            }

            is UIMessagePart.Tool -> {
                if (part.isLocallyOwned && part.toolName == "delegate_task" && part.delegation != null) {
                    // A stable, single-step row in either style keeps a non-tail stop action reachable.
                    flushThinkingSteps()
                    result.add(MessagePartBlock.ThinkingBlock(listOf(ThinkingStep.ToolStep(part, index))))
                } else if (part.isSuccessfulChartDisplay()) {
                    flushThinkingSteps()
                    result.add(MessagePartBlock.ChartBlock(part, index))
                } else {
                    currentThinkingSteps.add(ThinkingStep.ToolStep(part, index))
                }
            }

            is UIMessagePart.ServerTool -> {
                currentThinkingSteps.add(ThinkingStep.ServerToolStep(part, index))
            }

            is UIMessagePart.Notice -> {
                if (includeNotices) currentThinkingSteps.add(ThinkingStep.NoticeStep(part, index))
            }

            // 只承载 thoughtSignature 等元数据或纯空白（空格/换行/Tab）的文本不显示，也不打断思考块
            is UIMessagePart.Text if part.text.isBlank() -> Unit

            else -> {
                flushThinkingSteps()
                result.add(MessagePartBlock.ContentBlock(part, index))
            }
        }
    }
    flushThinkingSteps()
    return result
}

private fun UIMessagePart.Tool.isSuccessfulChartDisplay(): Boolean {
    if (toolName != CHART_DISPLAY_TOOL_NAME || executionState() != "RETURNED") return false
    val outputText = output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    val result = runCatching { JsonInstant.parseToJsonElement(outputText) }.getOrNull() as? JsonObject
    return (result?.get("success") as? JsonPrimitive)?.booleanOrNull == true
}
