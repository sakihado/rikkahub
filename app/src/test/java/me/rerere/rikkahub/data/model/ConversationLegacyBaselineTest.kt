package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.version
import me.rerere.rikkahub.data.ai.context.usageSummary
import me.rerere.ai.ui.canContinueFromBreakpoint
import me.rerere.rikkahub.data.ai.history.archive
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationLegacyBaselineTest {
    @Test
    fun `legacy branches preserve signed archived tools without inventing a breakpoint`() {
        // Handwritten, deliberately missing lastUsage, stopReason, step and checkpoint fields.
        val raw = checkNotNull(javaClass.getResource("/conversation/legacy-branches.json")).readText()
        val source = JsonInstant.decodeFromString<Conversation>(raw)
        val answer = source.currentMessages.last()
        // JsonInstant fingerprints captured before extracting the records (ab92ba49).
        assertEquals(listOf(
            "a6f045b5896025ef1115e942ab5c8703",
            "44d6e2c316f267b37c305e1a039aee01",
            "d179bbc255d30cb3fcdbbec2bd4f736d",
        ), answer.parts.map { it.version() })
        assertEquals("203e21202f2d902fc6c7d5ab76dd5b82", answer.version())
        val pinned = source.copy(contextState = source.contextState.copy(
            pins = setOf(ContextSource(answer.id, 1, "44d6e2c316f267b37c305e1a039aee01")),
        ))
        val fork = checkNotNull(pinned.fork(answer.id, emptySet()) { "$it.copy" })
        val reopened = JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(fork))
            .recoverInterruptedTurn()

        assertNotEquals(source.id, reopened.id)
        assertEquals("literal {{user}}", reopened.currentMessages.first().toText())
        val node = reopened.messageNodes.last()
        assertEquals(1, node.selectIndex)
        assertEquals(source.messageNodes.last().messages.map { it.id }, node.messages.map { it.id })
        val image = node.messages.first().parts.single() as UIMessagePart.Image
        assertEquals("file:///upload/example.png.copy", image.url)
        val reply = node.currentMessage
        assertEquals(answer, reply)
        assertTrue(reply.executionSegments.isEmpty())
        assertTrue(ContextHistory(reopened).units(reply.id)[1].pinned)
        assertTrue(reply.ignoreGoogleThoughtSignatures)
        val metadata = checkNotNull(reply.parts.first().metadata)
        assertEquals("fixture-sig", metadata.getValue("thoughtSignature").jsonPrimitive.content)
        assertEquals("fixture", metadata.getValue("signature_origin").jsonPrimitive.content)
        assertNull(reply.lastUsage)
        assertEquals(17, reply.usage?.promptTokens) // the raw legacy total is still present
        assertEquals(20, reply.usage?.totalTokens)
        assertNull(reply.inputContextTokens()) // tool loop of unknown size: never a last-step reading
        assertFalse(reopened.usageSummary(80).reported)
        assertNull(reply.committedPartCount)
        assertFalse(reply.canContinueFromBreakpoint())
        val tool = reply.getTools().single()
        assertTrue(tool.isExecuted)
        assertFalse(tool.outcomeUnknown)
        assertEquals("00000000-0000-4000-8000-000000000008", tool.archive()?.archiveId)
    }
}
