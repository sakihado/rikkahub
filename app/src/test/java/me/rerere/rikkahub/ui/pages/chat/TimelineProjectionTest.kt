package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.DelegationStamp
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.ResumePoint
import me.rerere.ai.util.isHistoryTrimmed
import me.rerere.bettertext.markdown.MarkdownBlock
import me.rerere.bettertext.markdown.MarkdownStreamParser
import me.rerere.bettertext.markdown.parseMarkdown
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.executionSource
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.TrimmedOutput
import me.rerere.rikkahub.data.model.visibleMarks
import me.rerere.rikkahub.service.ConversationDisplay
import me.rerere.rikkahub.service.TurnPreview
import me.rerere.rikkahub.ui.components.message.BubbleCorner
import me.rerere.rikkahub.ui.components.message.BubbleTailCorner
import me.rerere.rikkahub.ui.components.message.ThinkingStep
import me.rerere.rikkahub.ui.components.message.bubbleShape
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
    fun `live takeover splits a collapsed tool chain only at visible boundaries without publishing a segment`() {
        val model = Model(modelId = "shared", displayName = "Twin")
        val a = ProviderSetting.OpenAI(name = "A").executionSource(model)
        val b = ProviderSetting.Claude(name = "B").executionSource(model)
        val reply = UIMessage.assistant("").copy(
            parts = listOf(reasoning, pending.copy(retired = true)), committedPartCount = 2,
            executionSegments = listOf(ExecutionSegment(0, 1, a), ExecutionSegment(1, 2, a)),
            resumePoints = listOf(ResumePoint(2, AssistantStopReason.AWAITING_APPROVAL)),
        )
        assertTrue(reply.visibleMarks().isEmpty())
        val live = reply.copy(parts = reply.parts + reasoning + pending + UIMessagePart.Image("photo"),
            previewSource = b, outputStart = 2)
        val node = MessageNode.of(reply)
        val chat = Conversation.ofId(Uuid.random(), messages = listOf(node))
        val display = ConversationDisplay(chat, TurnPreview(chat.id, 1, "run", node.id, 1, live))
        val first = TimelineProjection.project(display, ContextHistory(chat), cache)
        val labels = first.items.filterIsInstance<TimelineItem.Source>().map { it.mark }
        assertEquals(listOf(0, 2), labels.map { it.start })
        assertEquals(listOf("Twin · A", "Twin · B"), labels.map { it.label })
        assertEquals(AssistantStopReason.AWAITING_APPROVAL, labels.last().after)
        assertEquals(listOf(listOf(0, 1), listOf(2, 3)), first.items.filterIsInstance<TimelineItem.Thinking>()
            .map { row -> row.steps.map { it.index } })
        assertEquals(4, first.items.filterIsInstance<TimelineItem.Attachment>().single().partIndex)
        assertEquals(listOf(node.id), first.indexMap.nodeIds.toList())
        assertTrue(chat.currentMessages.single().visibleMarks().isEmpty())
        val saved = live.copy(previewSource = null, committedPartCount = 5,
            executionSegments = reply.executionSegments + ExecutionSegment(2, 5, b))
        assertEquals(labels, saved.visibleMarks())
        val back = saved.copy(resumePoints = listOf(ResumePoint(1, AssistantStopReason.ERROR)))
        assertEquals(listOf(0, 1, 2), back.visibleMarks().map { it.start })
    }

    @Test
    fun `non-tail delegation remains visible by original part in both styles and only its row updates`() {
        val delegate = UIMessagePart.Tool(
            "reused", "delegate_task", "{}", approvalState = ToolApprovalState.Approved,
            outcomeUnknown = true, delegation = DelegationStamp("binding", 1, Uuid.random()),
        )
        val mirror = delegate.copy(owner = ToolExecutionOwner.SUBAGENT)
        val other = delegate.copy(delegation = DelegationStamp("sibling", 1, Uuid.random()))
        val message = UIMessage.assistant("").copy(parts = listOf(
            reasoning, delegate, other, notice, mirror, delegate.copy(delegation = null), server,
        ))
        val node = MessageNode.of(message)
        for (style in ChainOfThoughtStyle.entries) {
            fun project(current: UIMessage, previous: TimelineProjection? = null): TimelineProjection {
                val conversation = Conversation.ofId(Uuid.random(), messages = listOf(node.copy(messages = listOf(current))))
                return TimelineProjection.project(ConversationDisplay(conversation, null), ContextHistory(conversation),
                    cache, TimelineProjectionConfig(chainOfThoughtStyle = style), previous)
            }
            val first = project(message)
            val rows = first.items.filterIsInstance<TimelineItem.Thinking>()
            assertEquals(listOf(listOf(0), listOf(1), listOf(2), listOf(3, 4, 5, 6)), rows.map { row -> row.steps.map { it.index } })
            assertEquals(listOf(1, 1), rows.slice(1..2).map { it.collapsedVisibleCount })
            val changed = delegate.copy(outcomeUnknown = false, output = listOf(UIMessagePart.Text("result")))
            val next = project(message.copy(parts = message.parts.toMutableList().apply { set(1, changed) }), first)
            val updates = next.items.filterIsInstance<TimelineItem.Thinking>()
            assertEquals(first.items.map { it.key }, next.items.map { it.key })
            assertNotSame(rows[1], updates[1])
            assertSame(rows[2], updates[2])
            assertSame(rows[3], updates[3])
            assertEquals(changed, (updates[1].steps.single() as ThinkingStep.ToolStep).tool)
        }
    }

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
        val card = updated.exportCards(setOf(node.id)).single()
        assertEquals(step.tool, card.getTools().single())
        assertEquals(edited.visibleMarks(), card.visibleMarks())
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
        assertEquals(listOf(answer), c.exportCards(setOf(b.id)))
        assertEquals(2, (export.items[1] as TimelineItem.Markdown).partIndex)
    }

    @Test
    fun `nine paragraphs and text-code-text each stay three rendered slices in one visual bubble when paragraph split is off`() {
        val nineParagraphs = MessageNode.of(UIMessage.assistant(List(9) { "paragraph $it" }.joinToString("\n\n")))
        val textCodeText = MessageNode.of(UIMessage.assistant("intro\n\n```kt\nval a = 1\n```\n\noutro"))
        val conversation = Conversation.ofId(Uuid.random(), messages = listOf(nineParagraphs, textCodeText))
        val display = ConversationDisplay(conversation, null)
        val history = ContextHistory(conversation)

        val unsplit = TimelineProjection.project(display, history, cache)
        val nineSlices = unsplit.items.filterIsInstance<TimelineItem.Markdown>().filter { it.nodeId == nineParagraphs.id }
        assertEquals(3, nineSlices.size)
        assertEquals(listOf(BubbleSegment.FIRST, BubbleSegment.MIDDLE, BubbleSegment.LAST), nineSlices.map { it.bubbleSegment })
        assertEquals(1, unsplit.visualBubbles(nineParagraphs.id).size)

        val codeSlices = unsplit.items.filterIsInstance<TimelineItem.Markdown>().filter { it.nodeId == textCodeText.id }
        assertEquals(listOf(MARKDOWN, CODE, MARKDOWN), codeSlices.map { it.contentType })
        assertEquals(3, codeSlices.size)
        assertEquals(listOf(BubbleSegment.FIRST, BubbleSegment.MIDDLE, BubbleSegment.LAST), codeSlices.map { it.bubbleSegment })
        assertEquals(1, unsplit.visualBubbles(textCodeText.id).size)

        // Paragraph splitting enabled preserves separate visual bubbles per paragraph/block.
        val split = TimelineProjection.project(
            display, history, cache,
            TimelineProjectionConfig(splitAssistantParagraphs = true),
            previous = unsplit,
        )
        val splitNineSlices = split.items.filterIsInstance<TimelineItem.Markdown>().filter { it.nodeId == nineParagraphs.id }
        assertEquals(9, splitNineSlices.size)
        assertTrue(splitNineSlices.all { it.bubbleSegment == BubbleSegment.SINGLE })
        assertEquals(9, split.visualBubbles(nineParagraphs.id).size)

        val splitCodeSlices = split.items.filterIsInstance<TimelineItem.Markdown>().filter { it.nodeId == textCodeText.id }
        assertEquals(3, splitCodeSlices.size)
        assertTrue(splitCodeSlices.all { it.bubbleSegment == BubbleSegment.SINGLE })
        assertEquals(3, split.visualBubbles(textCodeText.id).size)
    }

    @Test
    fun `multi-table assistant part virtualizes independently inside one continuous bubble without merging non-markdown parts`() {
        val longMultiTableText = List(4) { "section $it\n\n$table" }.joinToString("\n\n") + "\n\n$code\n\nconclusion"
        val reply = UIMessage.assistant("").copy(
            parts = listOf(
                reasoning,
                UIMessagePart.Text(longMultiTableText),
                chart,
                UIMessagePart.Text("after chart\n\nsecond paragraph"),
                UIMessagePart.Image("file:///tmp/demo.png"),
            ),
            translation = "翻译内容",
        )
        val firstNode = MessageNode.of(reply)
        val nextAssistantNode = MessageNode.of(UIMessage.assistant("next turn\n\n$code"))
        val conversation = Conversation.ofId(Uuid.random(), messages = listOf(firstNode, nextAssistantNode))
        val projection = TimelineProjection.project(ConversationDisplay(conversation, null), ContextHistory(conversation), cache)

        val firstNodeMarkdown = projection.items.filterIsInstance<TimelineItem.Markdown>().filter { it.nodeId == firstNode.id }
        val part1Slices = firstNodeMarkdown.filter { it.partIndex == 1 }
        assertEquals(10, part1Slices.size)
        assertEquals(4, part1Slices.count { it.contentType == TABLE })
        assertEquals(BubbleSegment.FIRST, part1Slices.first().bubbleSegment)
        assertTrue(part1Slices.subList(1, part1Slices.lastIndex).all { it.bubbleSegment == BubbleSegment.MIDDLE })
        assertEquals(BubbleSegment.LAST, part1Slices.last().bubbleSegment)

        // Thinking, native chart, attachments, translation, and the next assistant message never merge into part 1's bubble.
        val allBubbles = projection.visualBubbles()
        assertEquals(3, allBubbles.size)
        assertEquals(part1Slices, allBubbles[0])
        assertEquals(listOf(BubbleSegment.SINGLE), allBubbles[1].map { it.bubbleSegment })
        assertEquals(listOf(BubbleSegment.FIRST, BubbleSegment.LAST), allBubbles[2].map { it.bubbleSegment })

        // Zero external spacing only inside the same continuous visual bubble (chat list & image export).
        projection.items.forEachIndexed { index, item ->
            val range = checkNotNull(projection.indexMap.nodeRange(item.nodeId))
            val firstInNode = index == range.first
            val chatSpacing = timelineItemTopSpacing(index = index, firstInNode = firstInNode, item = item)
            if (item is TimelineItem.Markdown && item.bubbleSegment.continuesFromPrevious) {
                assertEquals("chat index $index", 0.dp, chatSpacing)
                assertEquals("export index $index", 0.dp, exportItemTopSpacing(hasRenderedBlock = true, item = item))
            } else if (index > 0) {
                assertEquals(if (firstInNode) 12.dp else 4.dp, chatSpacing)
            }
        }
    }

    @Test
    fun `streaming new block transitions previous slice from LAST to MIDDLE and updates bubble shapes`() {
        val reply = UIMessage.assistant("").copy(stopReason = AssistantStopReason.RUNNING, committedPartCount = 0)
        val node = MessageNode.of(reply)
        val conversation = Conversation.ofId(Uuid.random(), messages = listOf(node))
        val history = ContextHistory(conversation)
        val parser = MarkdownStreamParser()
        fun stream(text: String, previous: TimelineProjection? = null): TimelineProjection {
            val preview = TurnPreview(conversation.id, 1, "turn", node.id, 0, reply.copy(parts = listOf(UIMessagePart.Text(text))))
            return TimelineProjection.project(
                ConversationDisplay(conversation, preview), history, cache, previous = previous, streamParser = parser,
            )
        }

        val step1 = stream("intro")
        val step1Slices = step1.items.filterIsInstance<TimelineItem.Markdown>()
        assertEquals(listOf(BubbleSegment.SINGLE), step1Slices.map { it.bubbleSegment })

        val step2 = stream("intro\n\n```kt\nval x = 1\n```", previous = step1)
        val step2Slices = step2.items.filterIsInstance<TimelineItem.Markdown>()
        assertEquals(listOf(BubbleSegment.FIRST, BubbleSegment.LAST), step2Slices.map { it.bubbleSegment })
        assertEquals(1, step2.visualBubbles(node.id).size)

        val step3 = stream("intro\n\n```kt\nval x = 1\n```\n\nafter", previous = step2)
        val step3Slices = step3.items.filterIsInstance<TimelineItem.Markdown>()
        assertEquals(listOf(BubbleSegment.FIRST, BubbleSegment.MIDDLE, BubbleSegment.LAST), step3Slices.map { it.bubbleSegment })
        // Previous LAST slice must not be stale-reused with its old LAST segment.
        assertNotSame(step2Slices[1], step3Slices[1])
        assertSame(step2Slices[0], step3Slices[0])
        assertEquals(1, step3.visualBubbles(node.id).size)

        assertEquals(
            RoundedCornerShape(topStart = BubbleTailCorner, topEnd = BubbleCorner, bottomEnd = 0.dp, bottomStart = 0.dp),
            bubbleShape(MessageRole.ASSISTANT, BubbleSegment.FIRST),
        )
        assertSame(RectangleShape, bubbleShape(MessageRole.ASSISTANT, BubbleSegment.MIDDLE))
        assertEquals(
            RoundedCornerShape(topStart = 0.dp, topEnd = 0.dp, bottomEnd = BubbleCorner, bottomStart = BubbleCorner),
            bubbleShape(MessageRole.ASSISTANT, BubbleSegment.LAST),
        )
    }

    @Test
    fun `whitespace-only text parts between tools neither break tool chains nor emit empty bubbles in chat or export`() {
        val toolA = UIMessagePart.Tool("t1", "workspace_shell", "{}")
        val toolB = UIMessagePart.Tool("t2", "workspace_read_file", "{}")
        for (blank in listOf("", "   ", "\n", "\n\n", "\t", " \n\t\r\n ")) {
            val reply = UIMessage.assistant("").copy(
                parts = listOf(toolA, UIMessagePart.Text(blank), pending, UIMessagePart.Text(blank), toolB),
            )
            val node = MessageNode.of(reply)
            val conversation = Conversation.ofId(Uuid.random(), messages = listOf(node))
            val display = ConversationDisplay(conversation, null)
            val history = ContextHistory(conversation)

            val chat = TimelineProjection.project(display, history, cache)
            assertEquals(listOf(HEADER, THINKING, FOOTER), chat.items.map { it.contentType })
            assertTrue(chat.visualBubbles(node.id).isEmpty())
            val thinking = chat.items[1] as TimelineItem.Thinking
            // Original part indices (0, 2, 4) are preserved for tool approval, ask_user drafts, and history trimming.
            assertEquals(listOf(0, 2, 4), thinking.steps.map { it.index })
            assertSame(pending, (thinking.steps[1] as ThinkingStep.ToolStep).tool)

            val export = TimelineProjection.project(
                display, history, cache,
                TimelineProjectionConfig(includeNotices = false, includeReasoning = false, selectedMessages = setOf(reply.id)),
            )
            assertEquals(listOf(HEADER, THINKING, FOOTER), export.items.map { it.contentType })
            assertEquals(listOf(0, 2, 4), (export.items[1] as TimelineItem.Thinking).steps.map { it.index })
            assertTrue(export.visualBubbles(node.id).isEmpty())
        }

        // Non-blank progress text between tools must still separate the two tool groups and preserve indentation.
        // Note: 4 leading spaces in CommonMark is an indented code block (`CODE`), followed by a paragraph (`MARKDOWN`),
        // which also verifies that Markdown's significant leading whitespace was NOT trimmed.
        val progressText = "    step summary\nnext line"
        val withProgress = UIMessage.assistant("").copy(
            parts = listOf(toolA, UIMessagePart.Text(progressText), toolB),
        )
        val progressNode = MessageNode.of(withProgress)
        val progressConv = Conversation.ofId(Uuid.random(), messages = listOf(progressNode))
        val progressProj = TimelineProjection.project(
            ConversationDisplay(progressConv, null), ContextHistory(progressConv), cache,
        )
        assertEquals(listOf(HEADER, THINKING, CODE, MARKDOWN, THINKING, FOOTER), progressProj.items.map { it.contentType })
        assertEquals(listOf(0), (progressProj.items[1] as TimelineItem.Thinking).steps.map { it.index })
        val progressSlices = progressProj.items.filterIsInstance<TimelineItem.Markdown>()
        assertEquals(listOf(BubbleSegment.FIRST, BubbleSegment.LAST), progressSlices.map { it.bubbleSegment })
        assertEquals(1, progressSlices.first().partIndex)
        assertEquals(progressText, progressProj.document(progressSlices.first(), cache).source)
        assertEquals(1, progressProj.visualBubbles(progressNode.id).size)
        assertEquals(listOf(2), (progressProj.items[4] as TimelineItem.Thinking).steps.map { it.index })
    }

    @Test
    fun `streaming leading newlines emit no empty bubble and recover cleanly once real content arrives`() {
        val toolA = UIMessagePart.Tool("t1", "workspace_shell", "{}", output = listOf(UIMessagePart.Text("ok")))
        val base = UIMessage.assistant("").copy(
            parts = listOf(toolA),
            committedPartCount = 1,
            stopReason = AssistantStopReason.RUNNING,
        )
        val node = MessageNode.of(base)
        val conversation = Conversation.ofId(Uuid.random(), messages = listOf(node))
        val history = ContextHistory(conversation)
        val parser = MarkdownStreamParser()
        fun stream(parts: List<UIMessagePart>, previous: TimelineProjection? = null): TimelineProjection {
            val preview = TurnPreview(conversation.id, 1, "turn", node.id, 0, base.copy(parts = parts))
            return TimelineProjection.project(
                ConversationDisplay(conversation, preview), history, cache, previous = previous, streamParser = parser,
            )
        }

        // Message just started with only whitespace before any tool or visible token: keeps Header/Footer loading slot, zero Markdown bubbles.
        val emptyStart = stream(listOf(UIMessagePart.Text("\n\n")))
        assertEquals(listOf(HEADER, FOOTER), emptyStart.items.map { it.contentType })
        assertTrue(emptyStart.visualBubbles(node.id).isEmpty())

        // Streaming whitespace after a tool call: tool chain stays intact, no empty Markdown bubble.
        val afterToolBlank = stream(listOf(toolA, UIMessagePart.Text("\n\n")), previous = emptyStart)
        assertEquals(listOf(HEADER, THINKING, FOOTER), afterToolBlank.items.map { it.contentType })
        assertTrue(afterToolBlank.visualBubbles(node.id).isEmpty())

        // Once real content arrives on the streaming tail, normal Markdown rendering and source preservation resume.
        val withAnswer = stream(listOf(toolA, UIMessagePart.Text("\n\nHello\n\n```kt\n  val indented = 1\n```")), previous = afterToolBlank)
        assertEquals(listOf(HEADER, THINKING, MARKDOWN, CODE, FOOTER), withAnswer.items.map { it.contentType })
        val slices = withAnswer.items.filterIsInstance<TimelineItem.Markdown>()
        assertEquals(listOf(BubbleSegment.FIRST, BubbleSegment.LAST), slices.map { it.bubbleSegment })
        assertEquals(1, slices.first().partIndex)
        assertEquals(1, withAnswer.visualBubbles(node.id).size)

        // Zero-block Markdown document (e.g. blank lines around HTML comment) produces no ghost Markdown item.
        val commentOnly = stream(listOf(toolA, UIMessagePart.Text("<!-- comment -->")), previous = withAnswer)
        assertEquals(listOf(HEADER, THINKING, FOOTER), commentOnly.items.map { it.contentType })
        assertTrue(commentOnly.visualBubbles(node.id).isEmpty())
    }
}
