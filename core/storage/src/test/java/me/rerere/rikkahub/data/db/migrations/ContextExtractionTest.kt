package me.rerere.rikkahub.data.db.migrations

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ContextExtractionTest {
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
}
