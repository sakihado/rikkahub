package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.editMessage
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.service.asUserMessage
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Test

class TransformNewPartsTest {
    private fun reply(vararg parts: UIMessagePart) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = parts.toList(),
    )

    private fun UIMessage.texts() = parts.filterIsInstance<UIMessagePart.Text>().map { it.text }

    private val saves = mutableListOf<String>()
    private val hooks = ChatStepHooks(GeneratedMediaSaver { url ->
        saves += url
        "file:///saved"
    }, { emptyList() }) { _, _ -> error("no provider") }

    @Test
    fun `send edit stream and resume preserve literal code and signed reasoning byte for byte`() = runTest {
        val code = "```kotlin\r\n{{user}} {% if %} keep\n```\n"
        val user = QueuedMessage(parts = listOf(UIMessagePart.Text(code))).asUserMessage()
        val chat = Conversation(assistantId = kotlin.uuid.Uuid.random(), messageNodes = listOf(user.toMessageNode()))
        val edited = chat.editMessage(user.id, listOf(UIMessagePart.Text(code + " {{char}}")))
        assertEquals(code, user.toText())
        assertEquals(code + " {{char}}", edited.currentMessages.single().toText())
        val metadata = buildJsonObject { put("thoughtSignature", "sig {{user}}"); put("encrypted_content", "cipher") }
        val original = reply(UIMessagePart.Reasoning(code, metadata = metadata), UIMessagePart.Text(code))
        val preview = hooks.previewStep(original, 0)
        assertEquals(original, preview)
        val completed = hooks.finishStep(original, 0)
        val prior = JsonInstant.encodeToString(completed.parts)
        val resumed = completed.copy(parts = completed.parts + UIMessagePart.Text(code))
        for (value in listOf(hooks.previewStep(resumed, 2), hooks.finishStep(resumed, 2))) {
            assertEquals(prior, JsonInstant.encodeToString(value.parts.take(2)))
            assertEquals(code, (value.parts.first() as UIMessagePart.Reasoning).reasoning)
            assertEquals(metadata, value.parts.first().metadata)
            assertEquals(listOf(code, code), value.texts())
        }
    }

    @Test
    fun `only finish saves newly generated images exactly once without losing their signature`() = runTest {
        val previous = UIMessagePart.Image("data:image/png;base64,old")
        val image = UIMessagePart.Image("data:image/png;base64,new", metadata = buildJsonObject { put("thoughtSignature", "s") })
        val message = reply(previous, UIMessagePart.Text("<think>ok</think>done"), image)
        repeat(6) { hooks.previewStep(message, 1) }
        assertEquals(emptyList<String>(), saves)
        val final = hooks.finishStep(message, 1)
        assertSame(previous, final.parts.first())
        assertEquals(image.copy(url = "file:///saved"), final.parts.last())
        hooks.finishStep(final, 1)
        assertEquals(listOf(image.url), saves)
    }

    @Test
    fun `think tags at the start of a later step are recognized`() = runTest {
        val message = reply(
            UIMessagePart.Reasoning(reasoning = "first thoughts"),
            UIMessagePart.Text("checking"),
            UIMessagePart.Tool(
                toolCallId = "call_1",
                toolName = "search",
                input = "{}",
                output = listOf(UIMessagePart.Text("result")),
            ),
            UIMessagePart.Text("<think>second thoughts</think>answer"),
        )

        val transformed = hooks.finishStep(message, newPartsFrom = 3)

        assertEquals(
            listOf("first thoughts", "second thoughts"),
            transformed.parts.filterIsInstance<UIMessagePart.Reasoning>().map { it.reasoning },
        )
        assertEquals(listOf("checking", "answer"), transformed.texts())
    }
}
