package me.rerere.rikkahub.service.acp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.ToolExecutionOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpMirrorTest {
    @Test fun `review data belongs to the card only and terminal updates replace the barrier in place`() {
        val mirror = AcpMirror()
        val card = mirror.permission(Json.parseToJsonElement("""{
            "toolCall":{"toolCallId":"remote","title":"inspect","rawInput":{"key":"private detail"}},
            "options":[{"optionId":"1","kind":"allow_once","name":"allow"}]
        }""").jsonObject)
        assertTrue("private detail" in card.detail)
        val barrier = mirror.barrier(card.toolCallId)
        assertEquals(1, barrier.committedPartCount)
        val started = barrier.getTools().single()
        assertTrue(started.outcomeUnknown)
        assertFalse("private detail" in started.toString())
        assertEquals(ToolExecutionOwner.ACP_REMOTE_AGENT, started.owner)
        mirror.update(Json.parseToJsonElement("""{
            "sessionUpdate":"tool_call_update","toolCallId":"remote","status":"completed"
        }""").jsonObject)
        val done = mirror.message.getTools().single()
        assertFalse(done.outcomeUnknown)
        assertEquals(started.owner, done.owner)
        assertEquals(started.toolCallId, done.toolCallId)
        assertTrue(started.outcomeUnknown)
    }
}
