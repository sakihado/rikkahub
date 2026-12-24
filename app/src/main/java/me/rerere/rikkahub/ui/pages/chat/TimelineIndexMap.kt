package me.rerere.rikkahub.ui.pages.chat

import kotlin.uuid.Uuid

/** 仅索引当前选中的分支。列表末尾的系统提示、加载占位和滚到底部哨兵不属于任何消息。 */
internal class TimelineIndexMap(private val items: List<TimelineItem>) {
    private val nodes = LinkedHashMap<Uuid, IntRange>()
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

    val nodeIds = nodes.keys.toList()
    private val positions = nodeIds.withIndex().associate { it.value to it.index }
    val itemCount get() = items.size
    val lastItem get() = items.lastIndex
    fun nodePosition(id: Uuid) = positions[id]
    fun first(id: Uuid): Int? = nodes[id]?.first
    fun previous(index: Int): Int? {
        val current = nodeIdAt(index) ?: return nodeIds.lastOrNull()?.let(::first)
        val previous = nodeIdAt(nodes.getValue(current).first - 1) ?: current
        return first(previous)
    }
    fun next(index: Int): Int? {
        val current = nodeIdAt(index) ?: return null
        return nodeIdAt(nodes.getValue(current).last + 1)?.let(::first)
    }
    fun through(nodeId: Uuid): List<Uuid> = positions[nodeId]?.let { nodeIds.take(it + 1) }.orEmpty()

    fun nodeRange(nodeId: Uuid): IntRange? = nodes[nodeId]
    fun messageRange(messageId: Uuid): IntRange? = messages[messageId]
    fun nodeIdAt(itemIndex: Int): Uuid? = items.getOrNull(itemIndex)?.nodeId
    fun messageIdAt(itemIndex: Int): Uuid? = items.getOrNull(itemIndex)?.messageId

    /** 置顶指向锚点第一项，补白只加到最后一条消息的末项，而不是锚点自身的末项。 */
    fun anchor(nodeId: Uuid): Anchor? = nodes[nodeId]?.let { Anchor(it.first, items.lastIndex) }

    data class Anchor(val firstItem: Int, val paddingItem: Int)
}
