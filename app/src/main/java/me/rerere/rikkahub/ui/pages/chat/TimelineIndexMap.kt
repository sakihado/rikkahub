package me.rerere.rikkahub.ui.pages.chat

import kotlin.uuid.Uuid

/** 仅索引当前选中的分支。列表末尾的系统提示、加载占位和滚到底部哨兵不属于任何消息。 */
internal class TimelineIndexMap(private val items: List<TimelineItem>) {
    private val nodes = HashMap<Uuid, IntRange>()
    private val messages = HashMap<Uuid, IntRange>()

    init {
        var first = 0
        while (first < items.size) {
            val owner = items[first]
            var end = first + 1
            while (end < items.size && items[end].nodeId == owner.nodeId) end++
            val range = first until end
            nodes[owner.nodeId] = range
            messages[owner.messageId] = range
            first = end
        }
    }

    fun nodeRange(nodeId: Uuid): IntRange? = nodes[nodeId]
    fun messageRange(messageId: Uuid): IntRange? = messages[messageId]
    fun nodeIdAt(itemIndex: Int): Uuid? = items.getOrNull(itemIndex)?.nodeId
    fun messageIdAt(itemIndex: Int): Uuid? = items.getOrNull(itemIndex)?.messageId

    /** 置顶指向锚点第一项，补白只加到最后一条消息的末项，而不是锚点自身的末项。 */
    fun anchor(nodeId: Uuid): Anchor? = nodes[nodeId]?.let { Anchor(it.first, items.lastIndex) }

    data class Anchor(val firstItem: Int, val paddingItem: Int)
}
