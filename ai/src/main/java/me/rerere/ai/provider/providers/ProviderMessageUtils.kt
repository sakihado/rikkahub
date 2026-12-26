package me.rerere.ai.provider.providers

import me.rerere.ai.ui.UIMessagePart

/**
 * 消息 parts 按工具边界分组的结果
 * - Content: 普通内容（Text、Image、Reasoning 等）
 * - Tools: 连续的已执行工具
 */
internal sealed class PartGroup {
    data class Content(val parts: List<UIMessagePart>) : PartGroup()
    // A response can interleave calls with model parts. Emit each call at its original
    // position but delay *all* results until the model's complete step has been emitted.
    data class Tools(val tools: List<UIMessagePart.Tool>, val results: List<UIMessagePart.Tool>) : PartGroup()
}

/**
 * 将消息 parts 按工具边界分组
 *
 * 例如 [Text1, Tool1, Tool2, Text2, Tool3] 会分组为:
 * - Content([Text1])
 * - Tools([Tool1, Tool2])
 * - Content([Text2])
 * - Tools([Tool3])
 *
 * 这样可以确保 tool_use/functionCall 后面紧跟 tool_result/functionResponse
 */
internal fun groupPartsByToolBoundary(parts: List<UIMessagePart>): List<PartGroup> {
    val groups = mutableListOf<PartGroup>()
    val calls = mutableListOf<UIMessagePart.Tool>()
    var start = 0
    var pending = 0
    fun content(end: Int) {
        if (start < end) groups.add(PartGroup.Content(parts.subList(start, end)))
    }
    fun flush() {
        if (calls.isEmpty()) return
        val results = calls.toList()
        groups.add(PartGroup.Tools(results.subList(pending, results.size), results))
        calls.clear()
        pending = 0
    }
    for ((i, part) in parts.withIndex()) {
        if (part !is UIMessagePart.Tool || !part.isExecuted) continue
        if (calls.isNotEmpty() && calls.last().stepIndex != part.stepIndex) flush()
        content(i)
        calls.add(part)
        val end = i + 1 + part.followingPartCount.coerceIn(0, parts.lastIndex - i)
        start = end
        if (end > i + 1) {
            groups.add(PartGroup.Tools(calls.subList(pending, calls.size).toList(), emptyList()))
            pending = calls.size
            groups.add(PartGroup.Content(parts.subList(i + 1, end)))
        }
        val next = parts.getOrNull(end) as? UIMessagePart.Tool
        if (next == null || !next.isExecuted || next.stepIndex != part.stepIndex) flush()
    }
    flush()
    content(parts.size)
    return groups
}
