package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.maintainCommittedConversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationIndexRecoveryTest {
    private val id = Uuid.random()
    private val healthy = listOf(UIMessage.user("kept"), UIMessage.assistant("alternate"))
    private fun row(position: Int) = MessageNodeEntity(
        Uuid.random().toString(), id.toString(), position, encodeNodeMessages(healthy), 1,
    )

    @Test
    fun `a malformed row cannot suppress healthy branches or move the page cursor backwards`() = runTest {
        val rows = List(66) { row(it) }.toMutableList()
        val broken = rows[63].copy(messages = "not json")
        rows[63] = broken
        val offsets = mutableListOf<Int>()
        val saved = readLegacyNodes(true) { limit, offset ->
            offsets += offset
            rows.drop(offset).take(limit)
        }
        assertEquals(listOf(0, 64, 66), offsets)
        assertEquals(rows.filterNot { it == broken }.map { it.id }, saved.map { it.id.toString() })
        assertTrue(saved.all { it.messages == healthy && it.selectIndex == 1 })
    }

    @Test
    fun `invalid stored identity and missing selection are isolated without inventing a new branch`() = runTest {
        val good = row(3)
        val rows = listOf(row(0).copy(id = "invalid"), row(1).copy(messages = "[]"), row(2).copy(selectIndex = 9), good)
        val nodes = readLegacyNodes(true) { limit, offset -> rows.drop(offset).take(limit) }
        assertEquals(good.id, nodes.single().id.toString())
        assertEquals(healthy, nodes.single().messages)
    }

    @Test
    fun `ordinary read keeps favorites and legacy surrogate repair without altering valid emoji`() = runTest {
        val good = UIMessage.user("hello 👜")
        val legacy = UIMessage.user("before \" end")
        val damaged = encodeNodeMessages(listOf(legacy)).replace("\\\"", "👜\"")
        val row = row(0).copy(messages = encodeNodeMessages(listOf(good)), selectIndex = 0)
        val rows = listOf(row, row(1).copy(messages = damaged, selectIndex = 0))
        val nodes = readLegacyNodes(false, setOf(Uuid.parse(row.id))) { limit, offset ->
            rows.drop(offset).take(limit)
        }
        assertTrue(nodes.first().isFavorite)
        assertEquals(good, nodes.first().currentMessage)
        assertEquals(listOf(UIMessagePart.Text("before �\" end")), nodes[1].currentMessage.parts)
    }

    @Test
    fun `a failed query is not a malformed record and never returns a partial index`() = runTest {
        for (failure in listOf(IllegalStateException("page unavailable"), CancellationException("cancelled"))) {
            val result = runCatching {
                readLegacyNodes(true) { _, offset -> if (offset == 0) listOf(row(0)) else throw failure }
            }
            assertSame(failure, result.exceptionOrNull())
        }
    }

    @Test
    fun `a failed index does not block checking removed attachments on the same node`() = runTest {
        val attachment = UIMessage.assistant("image").copy(parts = listOf(UIMessagePart.Image("file:///upload/old.png")))
        val node = MessageNode(messages = listOf(healthy.first(), attachment))
        val before = Conversation.ofId(id, messages = listOf(node))
        val after = before.copy(messageNodes = listOf(node.copy(messages = node.messages.take(1))))
        var checked = emptySet<String>()
        val complete = maintainCommittedConversation(before, after, { false }) { checked = it; true }
        assertEquals(setOf("file:///upload/old.png"), checked)
        assertFalse(complete)
        checked = emptySet()
        assertFalse(maintainCommittedConversation(before, after, { error("index unavailable") }) { checked = it; true })
        assertEquals(setOf("file:///upload/old.png"), checked)
    }

    @Test
    fun `an unselected branch retaining the attachment prevents cleanup`() = runTest {
        val part = UIMessagePart.Image("file:///upload/shared.png")
        val kept = UIMessage.user("kept image").copy(parts = listOf(part))
        val removed = healthy.last().copy(parts = listOf(part))
        val node = MessageNode(messages = listOf(healthy.first(), kept, removed))
        val before = Conversation.ofId(id, messages = listOf(node))
        val after = before.copy(messageNodes = listOf(node.copy(messages = node.messages.dropLast(1))))
        assertTrue(maintainCommittedConversation(before, after, { true }) { error("still in use") })
    }

    @Test
    fun `an index cancellation stops cleanup and a cleanup failure stays retryable`() = runTest {
        val media = healthy.first().copy(parts = listOf(UIMessagePart.Image("file:///upload/retry.png")))
        val before = Conversation.ofId(id, messages = listOf(MessageNode.of(media)))
        val after = before.copy(messageNodes = emptyList())
        val cancellation = CancellationException("stopped")
        val cancelled = runCatching {
            maintainCommittedConversation(before, after, { throw cancellation }) { error("cancelled") }
        }
        assertSame(cancellation, cancelled.exceptionOrNull())
        assertFalse(maintainCommittedConversation(before, after, { true }) { false })
    }
}
