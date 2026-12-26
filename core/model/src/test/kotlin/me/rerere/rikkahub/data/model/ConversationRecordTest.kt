package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationRecordTest {
    @Test
    fun `legacy selection keeps its model and exact part reference`() {
        val model = Uuid.random()
        val selected = Uuid.random()
        val raw = """{
            "assistantId":"${Uuid.random()}",
            "messageNodes":[{"selectIndex":1,"messages":[
                {"role":"assistant","parts":[{"type":"text","text":"other"}]},
                {"role":"assistant","id":"$selected","parts":[{"type":"text","text":"kept"}]}
            ]}],
            "config":{"chatModelId":"$model","defaults":{"local":[{"type":"removed"},{"type":"time_info"}]}},
            "contextState":{"pins":[{"messageId":"$selected","index":0,"version":"original"}]}
        }"""
        val source = JsonInstant.decodeFromString<Conversation>(raw).copy(originalConfig = "unreadable")
        val encoded = JsonInstant.encodeToString(source)
        assertFalse(encoded.contains("unreadable"))
        val restored = JsonInstant.decodeFromString<Conversation>(encoded)
        assertEquals(listOf("other", "kept"), restored.messageNodes.single().messages.map { it.toText() })
        assertEquals(selected, restored.currentMessages.single().id)
        assertEquals(model, restored.config?.modelId)
        assertEquals(listOf(LocalToolOption.TimeInfo), restored.config?.localTools)
        assertEquals(setOf(ContextSource(selected, 0, "original")), restored.contextState.pins)
    }
}
