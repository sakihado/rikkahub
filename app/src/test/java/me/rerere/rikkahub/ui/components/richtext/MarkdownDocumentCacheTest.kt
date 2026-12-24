package me.rerere.rikkahub.ui.components.richtext

import me.rerere.bettertext.markdown.MarkdownStreamParser
import me.rerere.bettertext.markdown.parseMarkdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MarkdownDocumentCacheTest {
    @Test
    fun `sealed document is reused and parser options belong to the key`() {
        var parses = 0
        val cache = MarkdownDocumentCache(parser = { source, softBreak ->
            parses++
            parseMarkdown(source, softBreakAsLineBreak = softBreak)
        })

        val first = cache.get("one\ntwo")
        assertSame(first, cache.get("one\ntwo"))
        assertNotSame(first, cache.get("one\ntwo", softBreakAsLineBreak = false))
        assertEquals(2, parses)
        assertEquals(2, cache.size)
        assertEquals("one\ntwo".length * 2, cache.retainedCharacterWeight)
    }

    @Test
    fun `least recently used documents are evicted by UTF-16 character weight`() {
        val cache = MarkdownDocumentCache(maxCharacterWeight = 4)
        val first = cache.get("aa")
        val second = cache.get("bb")
        assertSame(first, cache.get("aa"))

        cache.get("c")
        assertEquals(2, cache.size)
        assertEquals(3, cache.retainedCharacterWeight)
        assertSame(first, cache.get("aa"))
        val reloaded = cache.get("bb")
        assertNotSame(second, reloaded)
        assertSame(reloaded, cache.get("bb"))
        assertEquals(2, cache.size)
        assertEquals(4, cache.retainedCharacterWeight)
    }

    @Test
    fun `oversized and empty documents are returned without being retained`() {
        val cache = MarkdownDocumentCache(maxCharacterWeight = 3)
        val oversized = cache.get("four")
        assertEquals("four", oversized.source)
        assertEquals(0, cache.size)
        assertEquals(0, cache.retainedCharacterWeight)

        cache.get("")
        assertEquals(0, cache.size)
        cache.get("👜") // UTF-16 weight is two code units.
        assertEquals(2, cache.retainedCharacterWeight)
    }

    @Test
    fun `stream parser stays independent from the sealed LRU`() {
        val cache = MarkdownDocumentCache()
        val parser = MarkdownStreamParser()
        val preview = cache.parseStreaming("**partial", parser)

        assertEquals(0, cache.size)
        assertEquals(0, cache.retainedCharacterWeight)
        val sealed = cache.get("**partial")
        assertNotSame(preview, sealed)
        assertSame(sealed, cache.get("**partial"))
    }

    @Test
    fun `streaming cannot touch recency or evict history even when larger than the budget`() {
        val cache = MarkdownDocumentCache(maxCharacterWeight = 4)
        val oldest = cache.get("ab")
        val recent = cache.get("cd")
        val parser = MarkdownStreamParser()
        assertNotSame(oldest, cache.parseStreaming("ab", parser))
        repeat(10) { cache.parseStreaming("ab" + "x".repeat(it), parser) }
        cache.get("ef")
        assertSame(recent, cache.get("cd"))
        assertNotSame(oldest, cache.get("ab"))
        assertEquals(4, cache.retainedCharacterWeight)
        cache.get("1234")
        assertEquals(1, cache.size)
    }

    @Test
    fun `clear releases cached documents and resets weight`() {
        val cache = MarkdownDocumentCache()
        cache.get("remember me")
        cache.clear()
        assertEquals(0, cache.size)
        assertEquals(0, cache.retainedCharacterWeight)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `negative character budget is rejected`() {
        MarkdownDocumentCache(maxCharacterWeight = -1)
    }

    @Test
    fun `an unrelated hit completes while a cold background parse is blocked`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val cache = MarkdownDocumentCache(parser = { text, _ ->
            if (text == "slow") {
                entered.countDown()
                check(release.await(8, TimeUnit.SECONDS))
            }
            parseMarkdown(text)
        })
        try {
            val warm = cache.get("warm")
            val slow = pool.submit<Any> { cache.timeline("slow") }
            check(entered.await(3, TimeUnit.SECONDS))
            assertSame(warm, pool.submit<Any> { cache.get("warm") }.get(2, TimeUnit.SECONDS))
            cache.clear()
            release.countDown()
            slow.get(3, TimeUnit.SECONDS)
            assertEquals(0, cache.size)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `oversize handoff is a single slot separate from normal history and parser options`() {
        val cache = MarkdownDocumentCache(4)
        val warm = cache.get("warm")
        val first = cache.timeline("first")
        assertSame(first, cache.timeline("first"))
        assertNotSame(first, cache.get("first", false))
        cache.timeline("second")
        assertNotSame(first, cache.timeline("first"))
        assertSame(warm, cache.get("warm"))
        assertEquals(4, cache.retainedCharacterWeight)
        cache.clear()
        assertNotSame(first, cache.timeline("first"))
    }
}
