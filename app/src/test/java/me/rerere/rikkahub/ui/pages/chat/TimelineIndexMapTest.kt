package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.ConversationDisplay
import me.rerere.rikkahub.service.TurnPreview
import me.rerere.rikkahub.ui.components.richtext.MarkdownDocumentCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

class TimelineIndexMapTest {
    private val cache = MarkdownDocumentCache()
    private val question = MessageNode.of(UIMessage.user("question"))
    private val short = UIMessage.assistant("short")
    private val long = UIMessage.assistant("before\n\n```kt\nval value = 1\n```\n\nafter")
    private val branch = MessageNode(messages = listOf(long, short))
    private val followUp = MessageNode.of(UIMessage.user("more"))
    private val end = MessageNode.of(UIMessage.assistant("text\n\n| A | B |\n| --- | --- |\n| 1 | 2 |"))
    private val conversation = Conversation.ofId(Uuid.random(), messages = listOf(question, branch, followUp, end))

    @Test
    fun `branch switch shifts later ranges and anchor padding to the last real block`() {
        fun verify(projection: TimelineProjection, nodes: List<MessageNode>, ranges: List<IntRange>) {
            val map = projection.indexMap
            assertEquals(ranges.last().last + 1, projection.items.size)
            nodes.zip(ranges).forEach { (node, range) ->
                assertEquals(range, map.nodeRange(node.id))
                assertEquals(range, map.messageRange(node.currentMessage.id))
                assertEquals(TimelineIndexMap.Anchor(range.first, ranges.last().last), map.anchor(node.id))
                for (index in range) {
                    assertEquals(node.id, map.nodeIdAt(index))
                    assertEquals(node.currentMessage.id, map.messageIdAt(index))
                }
            }
            assertNull(map.nodeIdAt(-1))
            assertNull(map.messageIdAt(projection.items.size))
            assertNull(map.anchor(Uuid.random()))
        }
        val before = TimelineProjection.project(ConversationDisplay(conversation, null), ContextHistory(conversation), cache)
        verify(before, conversation.messageNodes, listOf(0..0, 1..5, 6..6, 7..10))
        assertNull(before.indexMap.messageRange(short.id))
        val switched = conversation.copy(messageNodes = listOf(question, branch.copy(selectIndex = 1), followUp, end))
        val after = TimelineProjection.project(ConversationDisplay(switched, null), ContextHistory(switched), cache, previous = before)
        verify(after, switched.messageNodes, listOf(0..0, 1..1, 2..2, 3..6))
        assertNull(after.indexMap.messageRange(long.id))
        assertSame(before.items[7], after.items[3])
        assertSame(before.items[10], after.items[6])
    }

    @Test
    fun `hidden alternative preview does not take over the selected message`() {
        val preview = TurnPreview(conversation.id, 1, "other", branch.id, 0, short.copy(parts = long.parts))
        val projection = TimelineProjection.project(ConversationDisplay(conversation, preview), ContextHistory(conversation), cache)
        assertNull(projection.indexMap.messageRange(short.id))
        assertEquals(1..5, projection.indexMap.messageRange(long.id))
        assertEquals(0, projection.items.filterIsInstance<TimelineItem.Markdown>().count { it.streaming })
    }

    @Test
    fun `empty transcript and preview only nodes do not create phantom indices`() {
        val empty = conversation.copy(messageNodes = emptyList())
        val history = ContextHistory(empty)
        val before = TimelineProjection.project(ConversationDisplay(empty, null), history, cache)
        assertNull(before.indexMap.nodeIdAt(0))
        assertNull(before.indexMap.anchor(branch.id))
        val preview = TurnPreview(empty.id, 1, "first", branch.id, 0, long)
        val projected = TimelineProjection.project(ConversationDisplay(empty, preview), history, cache, previous = before)
        assertEquals(0..4, projected.indexMap.nodeRange(branch.id))
        assertEquals(TimelineIndexMap.Anchor(0, 4), projected.indexMap.anchor(branch.id))
        assertEquals(0, empty.messageNodes.size)
    }

    @Test
    fun `navigation and range selection count logical nodes not table or footer rows`() {
        val map = TimelineProjection.project(ConversationDisplay(conversation, null), ContextHistory(conversation), cache).indexMap
        for (index in 1..5) {
            assertEquals(0, map.previous(index))
            assertEquals(6, map.next(index))
        }
        assertEquals(7, map.previous(map.itemCount))
        assertNull(map.next(8))
        val selection = ChatSelectionState()
        selection.start(map.through(branch.id))
        assertEquals(listOf(question.id, branch.id), selection.selectedItems.toList())
        selection.toggle(map.nodeIdAt(4)!!)
        assertEquals(listOf(question.id), selection.selectedItems.toList())
        selection.startAll()
        selection.reconcile(map.nodeIds)
        assertEquals(4, selection.selectedItems.distinct().size)
        selection.reconcile(map.nodeIds - branch.id)
        assertEquals(listOf(question.id, followUp.id, end.id), selection.selectedItems.toList())
    }
}
