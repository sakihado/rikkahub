package me.rerere.rikkahub.ui.components.richtext

import me.rerere.bettertext.markdown.MarkdownDocument
import me.rerere.bettertext.markdown.MarkdownStreamParser
import me.rerere.bettertext.markdown.parseMarkdown

/**
 * Page-scoped LRU for sealed Markdown documents. Weight is source UTF-16 character count; streaming
 * state is deliberately owned by its [MarkdownStreamParser] and never enters this cache.
 */
internal class MarkdownDocumentCache(
    private val maxCharacterWeight: Int = DEFAULT_MAX_CHARACTER_WEIGHT,
    private val parser: (String, Boolean) -> MarkdownDocument = { source, softBreakAsLineBreak ->
        parseMarkdown(source, softBreakAsLineBreak = softBreakAsLineBreak, streaming = false)
    },
) {
    private data class Key(val source: String, val softBreakAsLineBreak: Boolean)

    private val documents = LinkedHashMap<Key, MarkdownDocument>(16, 0.75f, true)
    private var retainedWeight = 0

    init {
        require(maxCharacterWeight >= 0) { "maxCharacterWeight must not be negative" }
    }

    /** Returns the same document instance while its content and parser options remain in the LRU. */
    @Synchronized
    fun get(source: String, softBreakAsLineBreak: Boolean = true): MarkdownDocument {
        val key = Key(source, softBreakAsLineBreak)
        documents[key]?.let { return it }

        val document = parser(source, softBreakAsLineBreak)
        val weight = source.length
        if (weight == 0 || weight > maxCharacterWeight) return document

        // Make room before adding, including when the chosen budget approaches Int.MAX_VALUE.
        if (retainedWeight > maxCharacterWeight - weight) {
            val iterator = documents.keys.iterator()
            while (retainedWeight > maxCharacterWeight - weight) {
                retainedWeight -= iterator.next().source.length
                iterator.remove()
            }
        }
        documents[key] = document
        retainedWeight += weight
        return document
    }

    /** Uses the caller's incremental parser without reading or changing the sealed-document LRU. */
    fun parseStreaming(source: String, parser: MarkdownStreamParser): MarkdownDocument =
        parser.parse(source, streaming = true)

    val size: Int
        @Synchronized get() = documents.size

    val retainedCharacterWeight: Int
        @Synchronized get() = retainedWeight

    @Synchronized
    fun clear() {
        documents.clear()
        retainedWeight = 0
    }

    companion object {
        const val DEFAULT_MAX_CHARACTER_WEIGHT = 256 * 1024
    }
}
