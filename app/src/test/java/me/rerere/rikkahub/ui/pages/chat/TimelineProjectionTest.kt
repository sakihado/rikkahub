package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.isHistoryTrimmed
import me.rerere.bettertext.markdown.MarkdownBlock
import me.rerere.bettertext.markdown.MarkdownStreamParser
import me.rerere.bettertext.markdown.parseMarkdown
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.TrimmedOutput
import me.rerere.rikkahub.service.ConversationDisplay
import me.rerere.rikkahub.service.TurnPreview
import me.rerere.rikkahub.ui.components.message.ThinkingStep
import me.rerere.rikkahub.ui.components.richtext.MarkdownDocumentCache
import me.rerere.rikkahub.ui.pages.chat.TimelineContentType.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class TimelineProjectionTest {
    private val cache = MarkdownDocumentCache()
    private val pending = UIMessagePart.Tool("ask", "ask_user", "{}", approvalState = ToolApprovalState.Pending)
    private val chart = UIMessagePart.Tool(
        "chart", "chart_display", "{}", output = listOf(UIMessagePart.Text("""{"success":true}""")),
    )
    private val notice = UIMessagePart.Notice("job", "finished")
    private val reasoning = UIMessagePart.Reasoning("thinking")
    private val server = UIMessagePart.ServerTool("search", "search_web", status = ServerToolStatus.COMPLETED)
    private val table = "| key | value |\n| --- | --- |\n| a | b |"
    private val code = "```kt\nval n = 42\n\n// $table\n```"

    @Test
    fun `one streaming part with eight tables preserves sealed item identity and approval visibility`() {
        val prefix = "closed\n\nprefix"
        val parts = listOf(reasoning, UIMessagePart.Text(""), pending, server, notice, reasoning, chart, UIMessagePart.Text(prefix))
        val reply = UIMessage.assistant("").copy(
            parts = parts, committedPartCount = parts.size, stopReason = AssistantStopReason.RUNNING,
        )
        val node = MessageNode.of(reply)
        val conversation = Conversation.ofId(Uuid.random(), messages = listOf(node))
        val history = ContextHistory(conversation)
        val tables = List(8) { table }.joinToString("\n\n")
        val parser = MarkdownStreamParser()
        fun project(tail: String, previous: TimelineProjection? = null): TimelineProjection {
            val text = UIMessagePart.Text("$tables\n\n$code\n\n$tail")
            val preview = TurnPreview(conversation.id, 1, "turn", node.id, 0, reply.copy(parts = parts + text))
            return TimelineProjection.project(
                ConversationDisplay(conversation, preview), history, cache, previous = previous, streamParser = parser,
            )
        }

        val first = project("growing")
        val types = listOf(HEADER, THINKING, CHART, MARKDOWN) + List(8) { TABLE } + listOf(CODE, MARKDOWN, FOOTER)
        assertEquals(types, first.items.map { it.contentType })
        val keys = listOf("header", "thinking:0", "chart:6", "markdown:7:0") +
            List(10) { "markdown:8:$it" } + "footer"
        assertEquals(keys.map { "${node.id}/${reply.id}/$it" }, first.items.map { it.key })
        val group = first.items[1] as TimelineItem.Thinking
        assertEquals(listOf(0, 2, 3, 4, 5), group.steps.map { it.index })
        assertEquals(4, group.collapsedVisibleCount)
        assertSame(pending, (group.steps.takeLast(group.collapsedVisibleCount).first() as ThinkingStep.ToolStep).tool)
        val sealed = cache.get(prefix)
        val next = project("growing more", first)
        assertEquals(first.items.map { it.key }, next.items.map { it.key })
        assertEquals(types, next.items.map { it.contentType })
        val tail = next.items.filterIsInstance<TimelineItem.Markdown>().single { it.streaming }
        next.items.forEachIndexed { i, item ->
            if (item === tail) assertNotSame(first.items[i], item) else assertSame("item $i", first.items[i], item)
        }
        assertTrue(next.document(tail, cache).source.endsWith("growing more"))
        assertSame(sealed, next.document(next.items[3] as TimelineItem.Markdown, cache))
        assertEquals(prefix.length, cache.retainedCharacterWeight)
        assertSame(reply, conversation.currentMessages.single())
    }

    @Test
    fun `committed semantic slices reassemble without reparsing or splitting nested blocks`() {
        val text = "[label][ref]\n\n- one\n  - two\n\n$table\n\n$code\n\n[ref]: https://example.org"
        val message = UIMessage.assistant(text).copy(stopReason = AssistantStopReason.RUNNING, committedPartCount = 1)
        val conversation = Conversation.ofId(Uuid.random(), messages = listOf(MessageNode.of(message)))
        val projection = TimelineProjection.project(ConversationDisplay(conversation, null), ContextHistory(conversation), cache)
        val items = projection.items.filterIsInstance<TimelineItem.Markdown>()
        assertEquals(listOf(MARKDOWN, TABLE, CODE), items.map { it.contentType })
        assertFalse(items.any { it.streaming })
        val original = cache.get(text)
        val reassembled = items.flatMap { projection.document(it, cache).blocks }
        assertEquals(parseMarkdown(text).blocks, reassembled)
        original.blocks.forEachIndexed { index, block -> assertSame(block, reassembled[index]) }
        assertTrue(reassembled[1] is MarkdownBlock.ListBlock)
    }

    @Test
    fun `export filters never renumber tools or turn a failed chart into a native card`() {
        val failed = chart.copy(output = listOf(UIMessagePart.Text("not JSON")))
        val message = UIMessage.assistant("").copy(
            parts = listOf(notice, reasoning, failed, pending, server, UIMessagePart.Image("img")), translation = "译文",
        )
        val event = MessageNode.of(UIMessage.user("").copy(parts = listOf(notice)))
        val conversation = Conversation.ofId(Uuid.random(), messages = listOf(event, MessageNode.of(message)))
        val projection = TimelineProjection.project(
            ConversationDisplay(conversation, null), ContextHistory(conversation), cache,
            TimelineProjectionConfig(includeNotices = false, includeReasoning = false, chainOfThoughtStyle = ChainOfThoughtStyle.TEXT),
        )
        assertEquals(listOf(HEADER, THINKING, IMAGE, TRANSLATION, FOOTER), projection.items.map { it.contentType })
        val group = projection.items[1] as TimelineItem.Thinking
        assertEquals(listOf(2, 3, 4), group.steps.map { it.index })
        assertEquals(2, group.collapsedVisibleCount)
        assertSame(failed, (group.steps.first() as ThinkingStep.ToolStep).tool)
        assertEquals(5, (projection.items[2] as TimelineItem.Attachment).partIndex)
    }

    @Test
    fun `context metadata and same id edits invalidate only the changed projection`() {
        val tool = UIMessagePart.Tool("call", "workspace_shell", "{}", listOf(UIMessagePart.Text("output")))
        val reply = UIMessage.assistant("").copy(parts = listOf(tool, UIMessagePart.Text("before")))
        val node = MessageNode.of(reply)
        val conversation = Conversation.ofId(Uuid.random(), messages = listOf(node))
        val first = TimelineProjection.project(ConversationDisplay(conversation, null), ContextHistory(conversation), cache)
        val edited = reply.copy(parts = listOf(tool, UIMessagePart.Text("edited")))
        val updated = conversation.upsertMessage(node.id, edited).copy(
            contextState = ConversationContext(trimmed = setOf(TrimmedOutput(reply.id, "call", 0, 6))),
        )
        val next = TimelineProjection.project(ConversationDisplay(updated, null), ContextHistory(updated), cache, previous = first)
        val step = (next.items[1] as TimelineItem.Thinking).steps.single() as ThinkingStep.ToolStep
        assertTrue(step.tool.isHistoryTrimmed())
        assertFalse(tool.isHistoryTrimmed())
        assertNotSame(first.items[2], next.items[2])
        assertEquals("edited", next.document(next.items[2] as TimelineItem.Markdown, cache).source)
        assertEquals("before", first.document(first.items[2] as TimelineItem.Markdown, cache).source)
    }

    @Test
    fun `compact messages stay lazy and paragraph mode only changes assistant clusters`() {
        val short = MessageNode.of(UIMessage.assistant("short"))
        val user = MessageNode.of(UIMessage.user("question\n\nmore"))
        val long = MessageNode.of(UIMessage.assistant(List(9) { "para $it" }.joinToString("\n\n")))
        val conversation = Conversation.ofId(Uuid.random(), messages = listOf(short, user, long))
        val display = ConversationDisplay(conversation, null)
        val history = ContextHistory(conversation)
        val normal = TimelineProjection.project(display, history, cache)
        assertEquals(1, cache.size)
        assertEquals(0..0, normal.indexMap.nodeRange(short.id))
        assertEquals(1..1, normal.indexMap.nodeRange(user.id))
        assertEquals(listOf(0..3, 4..7, 8..8), normal.items.filterIsInstance<TimelineItem.Markdown>()
            .filter { it.nodeId == long.id }.map { it.blocks })
        val split = TimelineProjection.project(display, history, cache, TimelineProjectionConfig(splitAssistantParagraphs = true), normal)
        assertEquals(1..1, split.indexMap.nodeRange(user.id))
        assertEquals(9, split.items.count { it.nodeId == long.id && it is TimelineItem.Markdown })
    }

    @Test
    fun `eight tables in an oversized assistant part parse once across all slices and reverse scroll`() {
        val text = List(8) { "x".repeat(33000) + "\n\n$table" }.joinToString("\n\n") + "\n\n$code\n\nend"
        var count = 0
        val cache = MarkdownDocumentCache(parser = { raw, _ -> count++; parseMarkdown(raw) })
        val conversation = Conversation.ofId(Uuid.random(), messages = listOf(MessageNode.of(UIMessage.assistant(text))))
        val result = TimelineProjection.project(ConversationDisplay(conversation, null), ContextHistory(conversation), cache)
        assertEquals(20, result.items.size)
        val slices = result.items.filterIsInstance<TimelineItem.Markdown>()
        assertEquals(8, slices.count { it.contentType == TABLE })
        for (slice in slices + slices.reversed()) assertEquals(1, result.document(slice, cache).blocks.size)
        assertEquals(1, count)
        assertEquals(0, cache.retainedCharacterWeight)
    }

    @Test
    fun `two mounted documents beyond the handoff limit share their own parents on reverse scroll`() {
        var parses = 0
        val docs = MarkdownDocumentCache(parser = { raw, _ -> parses++; parseMarkdown(raw) })
        val warm = docs.get("history")
        val prefix = "x".repeat(MarkdownDocumentCache.MAX_ACTIVE_CHARACTERS + 1)
        val nodes = listOf("a", "b").map { id ->
            val body = List(8) { "$id-$it\n\n$table" }.joinToString("\n\n")
            MessageNode.of(UIMessage.assistant("$id$prefix\n\n$body\n\n$code\n\nend"))
        }
        val conversation = Conversation.ofId(Uuid.random(), messages = nodes)
        val result = TimelineProjection.project(ConversationDisplay(conversation, null), ContextHistory(conversation), docs)
        val rows = nodes.map { node ->
            result.items.filterIsInstance<TimelineItem.Markdown>().filter { it.nodeId == node.id }
        }
        val mounted = rows.map { result.document(it.first(), docs) }
        val afterMount = parses
        for (index in rows.first().indices.toList() + rows.first().indices.reversed()) {
            for (items in rows) assertTrue(result.document(items[index], docs).blocks.isNotEmpty())
        }
        assertEquals(afterMount, parses)
        assertSame(warm, docs.get("history"))
        assertEquals(7, docs.retainedCharacterWeight)
        // Keep the first slice of each document live, exactly as two adjacent mounted rows do.
        mounted.forEachIndexed { index, slice ->
            assertSame(slice.blocks.first(), result.document(rows[index].first(), docs).blocks.first())
        }
    }

    @Test
    fun `committed image export is a filtered selection not the live overlay`() {
        val a = MessageNode.of(UIMessage.user("not selected"))
        val answer = UIMessage.assistant("").copy(parts = listOf(notice, reasoning, UIMessagePart.Text(table), chart))
        val b = MessageNode.of(answer)
        val c = Conversation.ofId(Uuid.random(), messages = listOf(a, b))
        val config = TimelineProjectionConfig(includeNotices = false, includeReasoning = false, selectedMessages = setOf(answer.id))
        val export = TimelineProjection.project(ConversationDisplay(c, null), ContextHistory(c), cache, config)
        assertEquals(listOf(HEADER, TABLE, CHART, FOOTER), export.items.map { it.contentType })
        assertEquals(listOf(b.id), export.indexMap.nodeIds)
        val live = TurnPreview(c.id, 1, "turn", b.id, 0, answer.copy(parts = listOf(UIMessagePart.Text("pending"))))
        val overlay = TimelineProjection.project(ConversationDisplay(c, live), ContextHistory(c), cache)
        assertTrue(overlay.isPreview(overlay.items.last()))
        assertFalse(overlay.matchesCommitted(answer))
        assertTrue(export.matchesCommitted(answer))
        assertEquals(2, (export.items[1] as TimelineItem.Markdown).partIndex)
    }
}
