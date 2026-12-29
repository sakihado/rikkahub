package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.model.attemptOnly
import me.rerere.rikkahub.data.ai.context.displayCard
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.bettertext.markdown.MarkdownBlock
import me.rerere.bettertext.markdown.MarkdownDocument
import me.rerere.bettertext.markdown.MarkdownInline
import me.rerere.bettertext.markdown.MarkdownStreamParser
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkahub.data.model.ReplyMark
import me.rerere.rikkahub.data.model.visibleMarks
import me.rerere.rikkahub.service.ConversationDisplay
import me.rerere.rikkahub.ui.components.message.MessagePartBlock
import me.rerere.rikkahub.ui.components.message.ThinkingStep
import me.rerere.rikkahub.ui.components.message.groupMessageParts
import me.rerere.rikkahub.ui.components.richtext.MarkdownDocumentCache
import java.lang.ref.WeakReference
import kotlin.uuid.Uuid

internal data class TimelineProjectionConfig(
    val splitAssistantParagraphs: Boolean = false,
    val chainOfThoughtStyle: ChainOfThoughtStyle = ChainOfThoughtStyle.CARD,
    val includeReasoning: Boolean = true,
    val includeNotices: Boolean = true,
    val selectedMessages: Set<Uuid>? = null,
)

internal enum class TimelineContentType {
    HEADER, SOURCE, THINKING, MARKDOWN, TABLE, CODE, CHART, IMAGE, VIDEO, AUDIO, DOCUMENT, TRANSLATION, FOOTER,
}

/**
 * Visual bubble role of a [TimelineItem.Markdown] slice, decoupled from lazy virtualization slices.
 * Multi-slice bubbles keep outer corners/padding only at [FIRST] and [LAST], with flat full-width
 * joins and standard Markdown block spacing across [FIRST] -> [MIDDLE] -> [LAST].
 */
internal enum class BubbleSegment {
    SINGLE,
    FIRST,
    MIDDLE,
    LAST;

    val isBubbleStart: Boolean
        get() = this == SINGLE || this == FIRST

    val isBubbleEnd: Boolean
        get() = this == SINGLE || this == LAST

    val continuesFromPrevious: Boolean
        get() = this == MIDDLE || this == LAST

    val continuesIntoNext: Boolean
        get() = this == FIRST || this == MIDDLE
}

/** Stable keys are independent of list position, preview length and the number of sibling blocks. */
internal sealed class TimelineItem(
    val nodeId: Uuid,
    val messageId: Uuid,
    blockId: String,
    val contentType: TimelineContentType,
) {
    val key = "$nodeId/$messageId/$blockId"
    val continuesBubbleFromPrevious: Boolean
        get() = this is Markdown && bubbleSegment.continuesFromPrevious

    class Header(node: Uuid, id: Uuid) : TimelineItem(node, id, "header", TimelineContentType.HEADER)
    class Footer(node: Uuid, id: Uuid) : TimelineItem(node, id, "footer", TimelineContentType.FOOTER)

    class Source(node: Uuid, id: Uuid, val mark: ReplyMark) :
        TimelineItem(node, id, "source:${mark.start}", TimelineContentType.SOURCE)

    class Thinking(node: Uuid, id: Uuid, val steps: List<ThinkingStep>, val collapsedVisibleCount: Int) :
        TimelineItem(node, id, "thinking:${steps.first().index}", TimelineContentType.THINKING)

    class Chart(node: Uuid, id: Uuid, val partIndex: Int, val tool: UIMessagePart.Tool) :
        TimelineItem(node, id, "chart:$partIndex", TimelineContentType.CHART)

    class Attachment(node: Uuid, id: Uuid, val partIndex: Int, val part: UIMessagePart, type: TimelineContentType) :
        TimelineItem(node, id, "attachment:$partIndex", type)

    class Translation(node: Uuid, id: Uuid, val text: String) :
        TimelineItem(node, id, "translation", TimelineContentType.TRANSLATION)

    /**
     * Sealed parts keep only coordinates, never an AST. Only the active preview holds block snapshots;
     * copy its small slices so reusing one cannot pin a previous version of the growing document.
     */
    class Markdown(
        node: Uuid,
        id: Uuid,
        val partIndex: Int,
        val blocks: IntRange?,
        type: TimelineContentType,
        val streaming: Boolean,
        val previewBlocks: List<MarkdownBlock>?,
        val oversized: ActiveDocument? = null,
        val bubbleSegment: BubbleSegment = BubbleSegment.SINGLE,
    ) : TimelineItem(node, id, "markdown:$partIndex:${blocks?.first ?: 0}", type)
}

/** Only mounted slices keep the parent alive. No history of strongly held over-budget ASTs. */
internal class ActiveDocument(document: MarkdownDocument) {
    private var reference = WeakReference(document)

    @Synchronized
    fun resolve(source: String, cache: MarkdownDocumentCache): MarkdownDocument =
        reference.get() ?: cache.timeline(source).also { reference = WeakReference(it) }
}

/** Read-only projection. [previous] is an optional sharing hint, never the source of a new turn. */
internal class TimelineProjection private constructor(
    val items: List<TimelineItem>,
    private val messages: Map<Uuid, UIMessage>,
    private val sources: Map<Uuid, UIMessage>,
    private val config: TimelineProjectionConfig,
    private val previewId: Uuid?,
) {
    val indexMap = TimelineIndexMap(items)

    fun message(item: TimelineItem): UIMessage = messages.getValue(item.messageId)
    fun matchesCommitted(message: UIMessage) = sources[message.id] == message
    fun isPreview(item: TimelineItem): Boolean = item.messageId == previewId

    fun source(item: TimelineItem.Markdown): String =
        (message(item).parts[item.partIndex] as UIMessagePart.Text).text

    fun document(item: TimelineItem.Markdown, cache: MarkdownDocumentCache): MarkdownDocument =
        item.document(source(item), cache)

    /**
     * Groups rendered [TimelineItem.Markdown] slices into visual bubbles in timeline order.
     * Non-markdown items (thinking, charts, attachments, translations, headers/footers) and
     * distinct messages/parts break visual continuity.
     */
    fun visualBubbles(nodeId: Uuid? = null): List<List<TimelineItem.Markdown>> {
        val result = mutableListOf<MutableList<TimelineItem.Markdown>>()
        var open: MutableList<TimelineItem.Markdown>? = null
        for (item in items) {
            if (nodeId != null && item.nodeId != nodeId) {
                open = null
                continue
            }
            if (item !is TimelineItem.Markdown) {
                open = null
                continue
            }
            val current = open
            if (item.continuesBubbleFromPrevious && current != null &&
                current.last().nodeId == item.nodeId &&
                current.last().messageId == item.messageId &&
                current.last().partIndex == item.partIndex
            ) {
                current.add(item)
            } else {
                val group = mutableListOf(item)
                result.add(group)
                open = group
            }
            if (item.bubbleSegment.isBubbleEnd) {
                open = null
            }
        }
        return result
    }

    companion object {
        /** Pass the page's parser across ticks of one live reply. No parser or previous projection is retained. */
        fun project(
            display: ConversationDisplay,
            history: ContextHistory,
            markdownCache: MarkdownDocumentCache,
            config: TimelineProjectionConfig = TimelineProjectionConfig(),
            previous: TimelineProjection? = null,
            streamParser: MarkdownStreamParser = MarkdownStreamParser(),
        ): TimelineProjection {
            val prior = previous?.takeIf { it.config == config }
            val messages = mutableMapOf<Uuid, UIMessage>()
            val sources = mutableMapOf<Uuid, UIMessage>()
            val preview = display.preview
            val items = buildList<TimelineItem> {
                for (node in display.nodes) {
                    if (node.attemptOnly) continue
                    if (config.selectedMessages?.contains(node.currentMessage.id) == false) continue
                    val message = history.displayCard(node.currentMessage)
                    val id = message.id
                    sources[id] = node.currentMessage
                    val live = preview?.nodeId == node.id && preview.messageId == id
                    val oldRange = prior?.indexMap?.nodeRange(node.id)
                    val old = if (oldRange != null && prior.items[oldRange.first].messageId == id) prior.messages[id] else null
                    // Do not scan the entire history through the LRU on every token, even after eviction.
                    if (oldRange != null && old == message && live == (prior.previewId == id)) {
                        messages[id] = message
                        addAll(prior.items.subList(oldRange.first, oldRange.last + 1))
                        continue
                    }
                    val body = projectBody(node.id, message, live, config, markdownCache, streamParser)
                    if (body.isEmpty() && (!config.includeNotices || !config.includeReasoning)) continue
                    messages[id] = message
                    val compact = (body.singleOrNull() is TimelineItem.Markdown && message.annotations.isEmpty()) ||
                        (message.role == MessageRole.USER && message.isNoticeOnly)
                    val start = size
                    if (!compact) add(TimelineItem.Header(node.id, id))
                    addAll(body)
                    if (!compact) add(TimelineItem.Footer(node.id, id))
                    if (oldRange != null && old != null) {
                        for (offset in 0 until minOf(size - start, oldRange.last - oldRange.first + 1)) {
                            val candidate = prior.items[oldRange.first + offset]
                            if (candidate.reusableFor(this[start + offset], old, message)) this[start + offset] = candidate
                        }
                    }
                }
            }
            return TimelineProjection(items, messages, sources, config, preview?.messageId)
        }
    }
}

private fun TimelineItem.reusableFor(next: TimelineItem, old: UIMessage, current: UIMessage): Boolean {
    if (key != next.key || contentType != next.contentType) return false
    return when (this) {
        is TimelineItem.Header, is TimelineItem.Footer -> true // Decorations read the current message by id.
        is TimelineItem.Source -> next is TimelineItem.Source && mark == next.mark
        is TimelineItem.Thinking -> next is TimelineItem.Thinking && steps == next.steps
        is TimelineItem.Chart -> next is TimelineItem.Chart && tool == next.tool
        is TimelineItem.Attachment -> next is TimelineItem.Attachment && part == next.part
        is TimelineItem.Translation -> next is TimelineItem.Translation && text == next.text
        is TimelineItem.Markdown -> next is TimelineItem.Markdown && blocks == next.blocks &&
            bubbleSegment == next.bubbleSegment &&
            streaming == next.streaming && previewBlocks == next.previewBlocks &&
            (previewBlocks != null || old.parts[partIndex] == current.parts[partIndex])
    }
}

private fun projectBody(
    node: Uuid,
    message: UIMessage,
    live: Boolean,
    config: TimelineProjectionConfig,
    cache: MarkdownDocumentCache,
    streamParser: MarkdownStreamParser,
): List<TimelineItem> = buildList {
    val id = message.id
    val marks = message.visibleMarks()
    val breaks = if (marks.isEmpty()) emptySet() else marks.mapTo(hashSetOf()) { it.start }
    var cursor = 0
    for (block in message.parts.groupMessageParts(config.includeNotices, config.includeReasoning, breaks)) {
        // Carry a boundary past hidden reasoning/empty signature slots to the first visible block.
        val before = cursor
        while (cursor < marks.size && marks[cursor].start <= block.firstPart) cursor++
        if (cursor > before) add(TimelineItem.Source(node, id, marks[cursor - 1]))
        when (block) {
            is MessagePartBlock.ThinkingBlock -> add(
                TimelineItem.Thinking(node, id, block.steps, block.collapsedVisibleCount(config.chainOfThoughtStyle)),
            )
            is MessagePartBlock.ChartBlock -> add(TimelineItem.Chart(node, id, block.index, block.tool))
            is MessagePartBlock.ContentBlock -> {
                val part = block.part
                if (part is UIMessagePart.Text) {
                    val tail = live && block.index == message.parts.lastIndex && block.index >= (message.committedPartCount ?: 0)
                    addMarkdown(node, message, block.index, part.text, tail, config, cache, streamParser)
                } else {
                    val type = when (part) {
                        is UIMessagePart.Image -> TimelineContentType.IMAGE
                        is UIMessagePart.Video -> TimelineContentType.VIDEO
                        is UIMessagePart.Audio -> TimelineContentType.AUDIO
                        is UIMessagePart.Document -> TimelineContentType.DOCUMENT
                        else -> continue // Legacy wire-only parts have no visual row.
                    }
                    add(TimelineItem.Attachment(node, id, block.index, part, type))
                }
            }
        }
    }
    message.translation?.let { add(TimelineItem.Translation(node, id, it)) }
}

private const val PARAGRAPHS_PER_CLUSTER = 4

private fun MutableList<TimelineItem>.addMarkdown(
    node: Uuid,
    message: UIMessage,
    partIndex: Int,
    text: String,
    tail: Boolean,
    config: TimelineProjectionConfig,
    cache: MarkdownDocumentCache,
    streamParser: MarkdownStreamParser,
) {
    // Ordinary single-line messages need no parsing until they actually enter the list's cache window.
    val simpleLine = '\n' !in text && '\r' !in text && '<' !in text &&
        !text.startsWith(' ') && !text.startsWith('\t') && !text.startsWith("```") && !text.startsWith("~~~")
    if (!tail && (message.role != MessageRole.ASSISTANT || simpleLine)) {
        add(TimelineItem.Markdown(node, message.id, partIndex, null, TimelineContentType.MARKDOWN, false, null))
        return
    }
    val doc = if (tail) cache.parseStreaming(text, streamParser) else cache.timeline(text)
    val blocks = doc.blocks
    if (blocks.isEmpty()) return
    val oversized = if (!tail && cache.overBudget(text)) ActiveDocument(doc) else null
    val limit = if (config.splitAssistantParagraphs) 1 else PARAGRAPHS_PER_CLUSTER
    val formulaEnds = if ("$$" in text) blocks.splitFormulaEnds() else emptyMap()
    var start = 0
    while (start < blocks.size) {
        val type = blocks[start].timelineType()
        var end = formulaEnds[start] ?: (start + 1).coerceAtMost(blocks.size)
        if (type == TimelineContentType.MARKDOWN) {
            while (end < blocks.size && end - start < limit && blocks[end].timelineType() == type) {
                end = formulaEnds[end] ?: end + 1
            }
        }
        val bubbleSegment = when {
            config.splitAssistantParagraphs && message.role == MessageRole.ASSISTANT -> BubbleSegment.SINGLE
            start == 0 && end >= blocks.size -> BubbleSegment.SINGLE
            start == 0 -> BubbleSegment.FIRST
            end >= blocks.size -> BubbleSegment.LAST
            else -> BubbleSegment.MIDDLE
        }
        add(TimelineItem.Markdown(
            node, message.id, partIndex, start until end, type,
            streaming = tail && end == blocks.size,
            previewBlocks = if (tail) blocks.subList(start, end).toList() else null,
            oversized = oversized,
            bubbleSegment = bubbleSegment,
        ))
        start = end
    }
}

// Blank lines inside a display formula can leave the two standalone delimiters in separate
// text paragraphs. Preserve the parser's nodes, but never start another lazy row between them.
private fun List<MarkdownBlock>.splitFormulaEnds(): Map<Int, Int> = buildMap {
    var open = -1
    this@splitFormulaEnds.forEachIndexed { index, block ->
        if (block !is MarkdownBlock.Paragraph) {
            open = -1
            return@forEachIndexed
        }
        val first = (block.content.firstOrNull() as? MarkdownInline.Text)?.text
        val last = (block.content.lastOrNull() as? MarkdownInline.Text)?.text
        if (open >= 0 && (last == "$$" || last?.endsWith("\n$$") == true)) {
            put(open, index + 1)
            open = -1
        } else if (first == "$$" || first?.startsWith("$$\n") == true) {
            open = index
        }
    }
}

private fun MarkdownBlock.timelineType() = when (this) {
    is MarkdownBlock.Table -> TimelineContentType.TABLE
    is MarkdownBlock.CodeBlock -> TimelineContentType.CODE
    else -> TimelineContentType.MARKDOWN
}

/** Keep document-wide references intact, even when this cell contains only one table. */
internal fun TimelineItem.Markdown.document(source: String, cache: MarkdownDocumentCache): MarkdownDocument {
    previewBlocks?.let { return MarkdownDocument(source, it) }
    val parent = oversized?.resolve(source, cache) ?: cache.timeline(source)
    val range = blocks ?: return parent
    if (range == parent.blocks.indices) return parent
    val slice = parent.blocks.subList(range.first, range.last + 1)
    return parent.copy(blocks = if (oversized == null) slice else MountedBlocks(parent, slice))
}

private class MountedBlocks(
    @Suppress("unused") private val parent: MarkdownDocument,
    private val slice: List<MarkdownBlock>,
) : AbstractList<MarkdownBlock>() {
    override val size get() = slice.size
    override fun get(index: Int) = slice[index]
}
