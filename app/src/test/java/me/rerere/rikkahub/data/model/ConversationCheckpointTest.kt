package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.migrations.ContextExtraction
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextProjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationCheckpointTest {
    private val messages = listOf(
        UIMessage.user("one"), UIMessage.assistant("first"), UIMessage.user("two"),
        UIMessage.assistant("second"), UIMessage.user("continue"),
    )
    // Stored rolling cards, not new stage writes. B really consumed A.
    private val firstCard = ContextCheckpoint(parentId = null,
        covered = messages.take(2).map { CoveredMessage(it.id, 1) }, handoff = "summary A")
    private val history = ContextHistory(messages, ConversationContext(checkpoints = listOf(
        firstCard, ContextCheckpoint(parentId = firstCard.id,
            covered = messages.drop(2).take(2).map { CoveredMessage(it.id, 1) }, handoff = "summary B"),
    )))

    @Test
    fun `v35 maintenance moves out of the transcript without changing other fields`() {
        val extraction = ContextExtraction()
        val id = Uuid.random()
        val raw = """[{"id":"$id","parts":[{"toolCallId":"op","metadata":{"signature":"s","trimmed":true,"trimmed_bytes":1200}}]}]"""
        extraction.accept("node", raw, 0)
        val old = JsonInstant.encodeToString(listOf(UIMessage.user("handoff")))
            .replaceFirst("{", "{\"isContextCheckpoint\":true,")
        extraction.accept("anchor", old, 0)
        assertEquals(id, extraction.state().checkpoints.single().covered.single().id)
        assertEquals("handoff", extraction.state().checkpoints.single().handoff)
        assertEquals(1200L, extraction.state().trimmed.single().bytes)
        assertTrue(extraction.updates.containsKey("anchor"))
        assertNull(extraction.updates["anchor"])
        assertTrue(extraction.updates["node"]!!.contains("signature"))
        assertFalse(extraction.updates["node"]!!.contains("trimmed"))
    }

    @Test
    fun `serializable chain keeps full transcript but sends only last handoff and tail`() {
        val stored = Json.encodeToString(history.state)
        val restored = ContextHistory(messages, Json.decodeFromString<ConversationContext>(stored))
        assertEquals(messages, restored.original)
        assertEquals(messages.takeLast(1), restored.active)
        val request = ContextProjection(restored).render()
        assertEquals(2, request.size)
        assertTrue(request.first().isSynthetic)
        assertTrue(request.first().toText().contains("summary B"))
        assertFalse(request.first().toText().contains("summary A"))
    }

    @Test
    fun `a changed prefix invalidates its descendants and switching back restores them`() {
        val switched = messages.toMutableList().also { it[1] = UIMessage.assistant("other") }
        assertNull(ContextHistory(switched, history.state).checkpoint)
        assertNull(ContextHistory(messages.drop(1), history.state).checkpoint)
        assertEquals("summary B", ContextHistory(messages, history.state).checkpoint?.handoff)
        assertEquals("summary A", ContextHistory(messages.take(3), history.state).checkpoint?.handoff)
    }

    @Test
    fun `editing or deleting an ancestor invalidates only its dependent handoffs`() {
        val first = history.checkpoints.first()
        val edited = history.state.revise(first.id, "revised")
        assertEquals("revised", ContextHistory(messages, edited).checkpoint?.handoff)
        assertEquals(messages, ContextHistory(messages, edited.revise(first.id, null)).active)
        assertEquals(messages.drop(2), ContextHistory(messages, history.state.revise(history.checkpoint!!.id, null)).active)
    }

    @Test
    fun `same-id content changes invalidate an in flight handoff but policy edits do not`() {
        val original = Conversation.ofId(Uuid.random(), messages = messages.map { it.toMessageNode() })
        val snapshot = ContextHistory(original)
        val changed = original.upsertMessage(original.messageNodes.last().id, messages.last().copy(parts = emptyList()))
        assertFalse(snapshot.matches(changed))
        val policy = ConversationContextPolicy(triggerTokens = 8192)
        assertTrue(snapshot.matches(original.copy(contextState = ConversationContext(policy = policy))))
    }

    @Test
    fun `regeneration sees neither later replies nor the abandoned alternative`() {
        val conversation = Conversation.ofId(Uuid.random(), messages = messages.map { it.toMessageNode() })
        val target = conversation.messageNodes[1].id
        assertEquals(messages.take(1), ContextHistory.recall(conversation, target, null))
        assertEquals(messages.take(2), ContextHistory.recall(conversation, target, messages[1].id))
        assertTrue(ContextHistory.recall(conversation, Uuid.random(), null).isEmpty())
    }
}
