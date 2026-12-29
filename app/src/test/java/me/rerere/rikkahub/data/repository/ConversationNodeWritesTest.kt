package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.deleteMessage
import me.rerere.rikkahub.data.model.selectBranch
import me.rerere.rikkahub.data.model.withNodeFavorite
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.FakeConversationStore
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationNodeWritesTest {
    private val a = MessageNode.of(UIMessage.user("a"))
    private val b = MessageNode(messages = listOf(UIMessage.assistant("b"), UIMessage.assistant("other")))
    private val c = MessageNode.of(UIMessage.user("c"))
    private val original = Conversation.ofId(Uuid.random(), messages = listOf(a, b, c))

    @Test
    fun `repeated tail writes and real finishGeneration only encode five changes`() = runTest {
        val nodes = List(512) { MessageNode.of(UIMessage.assistant("message $it")) }
        val initial = original.copy(messageNodes = nodes)
        val store = FakeConversationStore(initial)
        var maintenanceCalls = 0
        store.afterCommit = { maintenanceCalls++ }
        val session = ConversationSession(initial.id, Conversation.ofId(initial.id), this, store, {})
        session.initialize(load = { initial })
        val tail = nodes.last()
        for (step in 1..5) {
            session.update { it.upsertMessage(tail.id, tail.currentMessage.copy(stepCount = step)) }
            session.flush()
        }
        session.finishGeneration()
        session.flush()
        assertEquals(6, store.writes.size)
        assertEquals(6, maintenanceCalls)
        var encoded = 0
        val writes = store.writes.map { (previous, current) ->
            planLegacyWrites(previous, current) { messages ->
                encoded++
                encodeNodeMessages(messages)
            }
        }
        println("deleted=${writes.sumOf { it.removedNodeIds.size }} inserted=${writes.sumOf { it.inserts.size }} " +
            "updated=${writes.sumOf { it.updates.size }} encoded=$encoded")
        assertEquals(5, encoded)
        writes.forEachIndexed { index, plan ->
            assertEquals(0, plan.inserts.size + plan.removedNodeIds.size)
            if (index < 5) {
                val row = plan.updates.single()
                assertEquals(511, row.nodeIndex)
                assertEquals(tail.id.toString(), row.id)
                assertEquals(index + 1, JsonInstant.decodeFromString<List<UIMessage>>(row.messages).single().stepCount)
            } else assertEquals(0, plan.updates.size)
        }
    }

    @Test
    fun `new rows use full encoding and sanitize unpaired surrogates`() {
        val message = UIMessage.user("one\uD83Dtwo")
        val first = original.copy(messageNodes = listOf(MessageNode.of(message), b))
        val writes = planLegacyWrites(null, first)
        assertEquals(listOf(0, 1), writes.inserts.map { it.nodeIndex })
        assertEquals(listOf(first.id.toString()), writes.inserts.map { it.conversationId }.distinct())
        assertEquals(encodeNodeMessages(listOf(message.copy(parts = listOf(UIMessagePart.Text("one�two"))))),
            writes.inserts.first().messages)
        assertEquals(0, writes.updates.size + writes.removedNodeIds.size)
    }

    @Test
    fun `title favorite and transient message changes do not serialize nodes`() {
        val copy = original.copy(title = "renamed").withNodeFavorite(b.id, true)
            .upsertMessage(a.id, a.currentMessage.copy(isSynthetic = true))
        val writes = planLegacyWrites(original, copy) { error("non-persisted change encoded") }
        assertEquals(0, writes.inserts.size + writes.updates.size + writes.removedNodeIds.size)
    }

    @Test
    fun `selection and removing an unselected branch update only the shared row`() {
        val selected = original.selectBranch(b.id, 1)
        val switched = planLegacyWrites(original, selected)
        assertEquals(1, switched.updates.single().selectIndex)
        assertEquals(encodeNodeMessages(b.messages), switched.updates.single().messages)
        val removed = planLegacyWrites(original, checkNotNull(original.deleteMessage(b.messages.last().id)))
        assertEquals(encodeNodeMessages(listOf(b.currentMessage)), removed.updates.single().messages)
        assertEquals(0, removed.removedNodeIds.size + removed.inserts.size)
    }

    @Test
    fun `middle insert and removal shift positions but only the lost id is removed`() {
        val middle = MessageNode.of(UIMessage.user("new"))
        val longer = original.copy(messageNodes = listOf(a, middle, b, c))
        val inserted = planLegacyWrites(original, longer)
        assertEquals(middle.id.toString(), inserted.inserts.single().id)
        assertEquals(1, inserted.inserts.single().nodeIndex)
        assertEquals(listOf(2, 3), inserted.updates.map { it.nodeIndex })
        val shorter = planLegacyWrites(longer, original)
        assertEquals(setOf(middle.id), shorter.removedNodeIds)
        assertEquals(listOf(1, 2), shorter.updates.map { it.nodeIndex })
        assertEquals(listOf(b.id, c.id).map { it.toString() }, shorter.updates.map { it.id })
    }

    @Test
    fun `outcome unknown is durable even in an unselected branch`() {
        val tool = UIMessagePart.Tool("call", "test", "{}", stepIndex = 1)
        val reply = b.messages.last().copy(parts = listOf(tool), committedPartCount = 1)
        val before = original.upsertMessage(b.id, reply)
        val pending = reply.copy(parts = listOf(tool.copy(outcomeUnknown = true)))
        val after = before.upsertMessage(b.id, pending)
        val changed = planLegacyWrites(before, after).updates.single()
        assertEquals(0, changed.selectIndex)
        assertEquals(listOf(b.currentMessage, pending), JsonInstant.decodeFromString<List<UIMessage>>(changed.messages))
    }

    @Test
    fun `deleting the last branch removes the node even when it was a favorite`() {
        val before = original.withNodeFavorite(c.id, true)
        val writes = planLegacyWrites(before, checkNotNull(before.deleteMessage(c.currentMessage.id)))
        assertEquals(setOf(c.id), writes.removedNodeIds)
        assertEquals(0, writes.updates.size + writes.inserts.size)
    }

    @Test
    fun `recovery rewrites all known nodes without inferring unknown deletions`() {
        val writes = planLegacyWrites(original, original, rewriteKnown = true)
        assertEquals(listOf(0, 1, 2), writes.updates.map { it.nodeIndex })
        assertEquals(0, writes.removedNodeIds.size + writes.inserts.size)
    }

    @Test
    fun `unscoped finalization never changes historical reasoning`() = runTest {
        val entry = me.rerere.rikkahub.data.model.AuthoredText(b.role, listOf(UIMessagePart.Reasoning("unfinished", finishedAt = null)))
        val candidate = me.rerere.rikkahub.data.model.HistoryCandidate(entry.id, null, listOf(entry))
        val before = original.copy(messageNodes = listOf(MessageNode(candidates = listOf(candidate))))
        val store = FakeConversationStore(before)
        val session = ConversationSession(before.id, Conversation.ofId(before.id), this, store, {})
        session.initialize(load = { before })
        val finished = session.finishGeneration()
        assertEquals(before.messageNodes, finished.messageNodes)
        assertEquals(0, planNodeWrites(before, finished).updates.size)
    }

    @Test
    fun `duplicate identities and unrelated baselines are rejected`() {
        val duplicate = original.copy(messageNodes = listOf(a, a))
        assertThrows(IllegalArgumentException::class.java) { planLegacyWrites(null, duplicate) }
        assertThrows(IllegalArgumentException::class.java) { planLegacyWrites(duplicate, original) }
        assertThrows(IllegalArgumentException::class.java) { planLegacyWrites(original, original.copy(id = Uuid.random())) }
    }
}
