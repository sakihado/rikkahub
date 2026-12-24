package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessage
import me.rerere.bettertext.markdown.MarkdownBlock
import me.rerere.bettertext.markdown.parseMarkdown
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.ConversationDisplay
import me.rerere.rikkahub.service.TurnPreview
import me.rerere.rikkahub.ui.components.richtext.MarkdownDocumentCache
import me.rerere.rikkahub.ui.pages.chat.TimelineItem
import me.rerere.rikkahub.ui.pages.chat.TimelineProjection
import me.rerere.rikkahub.ui.pages.chat.TimelineProjectionConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Exercise the same semantic paragraph mode used by assistant bubbles, not a source-line splitter. */
class MarkdownParagraphsTest {
    private fun paragraphs(text: String, live: Boolean = false, expectedSlices: List<Int>? = null): List<MarkdownBlock> {
        val message = UIMessage.assistant(text)
        val node = MessageNode.of(message)
        val conversation = Conversation.ofId(Uuid.random(), messages = listOf(node))
        val preview = if (live) TurnPreview(conversation.id, 1, "turn", node.id, 0, message) else null
        val cache = MarkdownDocumentCache()
        val projection = TimelineProjection.project(
            ConversationDisplay(conversation, preview), ContextHistory(conversation), cache,
            TimelineProjectionConfig(splitAssistantParagraphs = true),
        )
        val items = projection.items.filterIsInstance<TimelineItem.Markdown>()
        val slices = items.map { projection.document(it, cache).blocks }
        if (expectedSlices != null) assertEquals(expectedSlices, slices.map { it.size })
        else assertTrue(slices.all { it.size <= 1 })
        val blocks = slices.flatten()
        if (!live) assertEquals(parseMarkdown(text).blocks, blocks)
        return blocks
    }

    @Test fun `splits on blank lines`() {
        assertEquals(3, paragraphs("上午去超市。\n\n下午看电影。\n\n\n晚上吃饭。\n").size)
    }

    @Test fun `keeps single line breaks inside a paragraph`() {
        assertEquals(2, paragraphs("第一行\n第二行\n\n第三行").size)
    }

    @Test fun `does not split inside fenced code block`() {
        val blocks = paragraphs("看代码：\n\n```kotlin\nval a = 1\n\nval b = 2\n```\n\n完毕")
        assertEquals(3, blocks.size)
        assertTrue((blocks[1] as MarkdownBlock.CodeBlock).code.contains("1\n\nval b"))
    }

    @Test fun `unclosed fence keeps the rest together while streaming`() {
        val blocks = paragraphs("前言\n\n```\na\n\nb", live = true)
        assertEquals(2, blocks.size)
        assertTrue((blocks[1] as MarkdownBlock.CodeBlock).code.contains("a\n\nb"))
    }

    @Test fun `longer fence is not closed by shorter one`() {
        assertTrue(paragraphs("````\n```\n\n```\n````").single() is MarkdownBlock.CodeBlock)
    }

    @Test fun `does not split inside math block`() {
        paragraphs("公式\n\n$$\na = b\n\nc = d\n$$\n\n正文", expectedSlices = listOf(1, 2, 1))
        paragraphs("公式\n\n\\[\na = b\n\nc = d\n\\]", expectedSlices = listOf(1, 1))
    }

    @Test fun `open formula cannot swallow a later table`() {
        val blocks = paragraphs("$$\nunfinished\n\n| key | value |\n| --- | --- |\n| a | b |\n\nend\n$$")
        assertTrue(blocks[1] is MarkdownBlock.Table)
    }

    @Test fun `indented continuation stays with list item`() {
        val blocks = paragraphs("- 第一项\n\n  补充说明\n\n普通段落")
        assertEquals(2, blocks.size)
        assertTrue(blocks.first() is MarkdownBlock.ListBlock)
    }

    @Test fun `blank text yields nothing`() {
        assertTrue(paragraphs("\n \n").isEmpty())
    }
}
