package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.executionSourceAt
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationModelSnapshotTest {
    @Test
    fun `legacy labels remain readable but never certify execution`() {
        val raw = """{
            "role":"assistant", "parts":[{"type":"text","text":"old"}],
            "modelId":"00000000-0000-4000-8000-000000000007",
            "modelSnapshot":{"modelId":"model-a","displayName":"Old Name"}
        }"""
        val old = JsonInstant.decodeFromString<UIMessage>(raw)
        val reopened = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(old))
        val shown = reopened.snapshotModel()
        assertEquals(Uuid.parse("00000000-0000-4000-8000-000000000007"), shown?.id)
        assertEquals("model-a", shown?.modelId)
        assertEquals("Old Name", shown?.displayName)
        assertNull(reopened.executionSourceAt(0))
        assertNull(reopened.copy(legacyModelSnapshot = null).snapshotModel())
    }
}
