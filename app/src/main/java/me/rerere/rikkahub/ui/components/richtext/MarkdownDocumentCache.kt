package me.rerere.rikkahub.ui.components.richtext

import me.rerere.bettertext.markdown.MarkdownDocument
import me.rerere.bettertext.markdown.MarkdownStreamParser
import me.rerere.bettertext.markdown.parseMarkdown
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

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
    private data class Key(val source: String, val softBreakAsLineBreak: Boolean) {
        private val hash = 31 * source.hashCode() + softBreakAsLineBreak.hashCode()
        override fun hashCode() = hash
    }

    private val documents = LinkedHashMap<Key, MarkdownDocument>(16, 0.75f, true)
    private var retainedWeight = 0
    private var generation = 0L
    private val pending = mutableMapOf<Key, FutureTask<MarkdownDocument>>()
    // One bounded hand-off slot, not an admission to the history LRU. Larger documents are
    // shared by their mounted slices only (ActiveDocument), never kept strongly by history.
    private var active: MarkdownDocument? = null

    init {
        require(maxCharacterWeight >= 0) { "maxCharacterWeight must not be negative" }
    }

    fun get(source: String, softBreakAsLineBreak: Boolean = true): MarkdownDocument =
        load(Key(source, softBreakAsLineBreak), timeline = false)

    fun overBudget(source: String) = source.length > maxCharacterWeight

    fun timeline(source: String): MarkdownDocument = load(Key(source, true), timeline = true)

    private fun load(key: Key, timeline: Boolean): MarkdownDocument {
        // Hashing a new long string and running the parser must both stay outside the page lock.
        val epoch: Long
        val task = synchronized(this) {
            documents[key]?.let { return it }
            if (timeline) active?.takeIf { it.source == key.source }?.let { return it }
            epoch = generation
            pending.getOrPut(key) {
                FutureTask { parser(key.source, key.softBreakAsLineBreak) }
            }
        }
        try {
            task.run() // FutureTask is single-shot. Only identical misses wait on the same task.
            val parsed = task.get()
            return synchronized(this) {
                if (generation == epoch) {
                    val weight = key.source.length
                    if (weight in 1..maxCharacterWeight) {
                        if (documents[key] == null) admit(key, parsed, weight)
                    } else if (timeline && weight in 1..MAX_ACTIVE_CHARACTERS) {
                        active = parsed
                    }
                }
                parsed
            }
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } finally {
            synchronized(this) { if (task.isDone) pending.remove(key, task) }
        }
    }

    private fun admit(key: Key, document: MarkdownDocument, weight: Int) {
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
        generation++
        pending.clear()
        active = null
        documents.clear()
        retainedWeight = 0
    }

    companion object {
        const val MAX_ACTIVE_CHARACTERS = 1024 * 1024
        const val DEFAULT_MAX_CHARACTER_WEIGHT = 256 * 1024
    }
}
