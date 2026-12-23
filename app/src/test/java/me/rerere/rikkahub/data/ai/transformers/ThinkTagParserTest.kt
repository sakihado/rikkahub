package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.time.Instant

class ThinkTagParserTest {
    private val now = Instant.parse("2026-08-20T00:00:00Z")

    @Test
    fun `think tag at start should be converted to reasoning`() {
        val result = transform("<think>reason</think>answer")

        assertEquals("reason", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals("answer", result.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        assertEquals(now, result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `think tag in visible answer should be preserved`() {
        val text = "The literal `<think>` tag should stay visible."

        assertEquals(listOf(UIMessagePart.Text(text)), transform(text).parts)
    }

    @Test
    fun `native reasoning should prevent fallback tag parsing`() {
        val nativeReasoning = UIMessagePart.Reasoning("native reasoning")
        val text = UIMessagePart.Text("answer mentions <think> without a closing tag")
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(nativeReasoning, text),
        )

        val result = ThinkTagParser.parse(message, 0, now, finished = true)

        assertEquals(listOf(nativeReasoning, text), result.parts)
    }

    @Test
    fun `later think tags should remain visible`() {
        val result = transform("<think>reason</think>answer <think>literal")

        assertEquals("reason", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals("answer <think>literal", result.parts.filterIsInstance<UIMessagePart.Text>().single().text)
    }

    @Test
    fun `think tag in a later text part should be preserved`() {
        val parts = listOf(
            UIMessagePart.Text("visible answer"),
            UIMessagePart.Text("<think>literal"),
        )
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = parts)

        val result = ThinkTagParser.parse(message, 0, now, finished = true)

        assertEquals(parts, result.parts)
    }

    @Test
    fun `unclosed prefix tag should remain unfinished while streaming`() {
        val message = UIMessage.assistant("<think>reason in progress")

        val result = ThinkTagParser.parse(message, 0, now, finished = false)

        assertEquals("reason in progress", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertNull(result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `generation finish should close reasoning created by visual transform`() {
        val message = UIMessage.assistant("<think>reason in progress")
        val visualResult = ThinkTagParser.parse(message, 0, now, finished = false)

        val finishedResult = ThinkTagParser.parse(visualResult, 0, now, finished = true)

        assertEquals(now, finishedResult.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `never strips a signed text part or the literal in an earlier step`() {
        for (key in listOf("thoughtSignature", "interactions_signature", "signature", "encrypted_content")) {
            val original = UIMessage.assistant("unchanged").copy(parts = listOf(
                UIMessagePart.Text("<think>earlier</think>"),
                UIMessagePart.Text("<think>signed</think>", metadata = kotlinx.serialization.json.buildJsonObject {
                    put(key, kotlinx.serialization.json.JsonPrimitive("signed {{user}}"))
                }),
            ))
            assertEquals(original, ThinkTagParser.parse(original, 1, now, finished = false))
            assertEquals(original, ThinkTagParser.parse(original, 1, now, finished = true))
        }
    }

    private fun transform(text: String): UIMessage {
        val message = UIMessage.assistant(text)
        return ThinkTagParser.parse(message, 0, now, finished = true)
    }
}
