package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Clock

class ChatMessageCotTest {
    @Test
    fun `groupMessageParts skips empty google signature carrier parts`() {
        val now = Clock.System.now()
        val parts = listOf(
            UIMessagePart.Reasoning(
                reasoning = "",
                createdAt = now,
                finishedAt = now,
                metadata = GoogleThoughtMetadata(thoughtSignature = "sig-thought", isThought = true).toMetadata(),
            ),
            UIMessagePart.Text(
                text = "Visible answer",
            ),
            UIMessagePart.Text(
                text = "",
                metadata = GoogleThoughtMetadata(thoughtSignature = "sig-tail").toMetadata(),
            ),
        )

        val blocks = parts.groupMessageParts()
        assertEquals(1, blocks.size)
        val contentBlock = blocks.single() as MessagePartBlock.ContentBlock
        assertTrue(contentBlock.part is UIMessagePart.Text)
        assertEquals("Visible answer", (contentBlock.part as UIMessagePart.Text).text)
    }

    @Test
    fun `groupMessageParts keeps active loading reasoning even when text is initially empty`() {
        val now = Clock.System.now()
        val parts = listOf(
            UIMessagePart.Reasoning(
                reasoning = "",
                createdAt = now,
                finishedAt = null,
            ),
            UIMessagePart.Text("Answer"),
        )

        val blocks = parts.groupMessageParts()
        assertEquals(2, blocks.size)
        assertTrue(blocks[0] is MessagePartBlock.ThinkingBlock)
        assertTrue(blocks[1] is MessagePartBlock.ContentBlock)
    }

    @Test
    fun `groupMessageParts ignores whitespace-only text parts between tools while preserving original indices`() {
        val toolA = UIMessagePart.Tool("call-1", "workspace_shell", "{}")
        val toolB = UIMessagePart.Tool("call-2", "workspace_read_file", "{}")
        val blankSamples = listOf("", "   ", "\n", "\n\n", "\t", " \r\n\t ")

        for (sample in blankSamples) {
            val parts = listOf(
                toolA,
                UIMessagePart.Text(
                    text = sample,
                    metadata = GoogleThoughtMetadata(thoughtSignature = "sig-blank").toMetadata(),
                ),
                toolB,
            )
            val blocks = parts.groupMessageParts()
            assertEquals("sample=${sample.encodeToByteArray().contentToString()}", 1, blocks.size)
            val thinking = blocks.single() as MessagePartBlock.ThinkingBlock
            assertEquals(listOf(0, 2), thinking.steps.map { it.index })
            // Raw parts and metadata stay untouched.
            assertEquals(sample, (parts[1] as UIMessagePart.Text).text)
        }
    }

    @Test
    fun `groupMessageParts keeps non-blank progress text between tools without trimming indentation`() {
        val toolA = UIMessagePart.Tool("call-1", "workspace_shell", "{}")
        val progress = "  Checking workspace...\n"
        val toolB = UIMessagePart.Tool("call-2", "workspace_read_file", "{}")
        val parts = listOf(toolA, UIMessagePart.Text(progress), toolB)

        val blocks = parts.groupMessageParts()
        assertEquals(3, blocks.size)
        val firstThinking = blocks[0] as MessagePartBlock.ThinkingBlock
        val middleContent = blocks[1] as MessagePartBlock.ContentBlock
        val secondThinking = blocks[2] as MessagePartBlock.ThinkingBlock

        assertEquals(listOf(0), firstThinking.steps.map { it.index })
        assertEquals(1, middleContent.index)
        assertEquals(progress, (middleContent.part as UIMessagePart.Text).text)
        assertEquals(listOf(2), secondThinking.steps.map { it.index })
    }
}
