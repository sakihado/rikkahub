package me.rerere.ui.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffViewTest {
    @Test fun `ordinary and empty lines are unchanged`() {
        assertEquals("+ normal change", truncateDiffLine("+ normal change"))
        assertEquals("", truncateDiffLine(""))
    }

    @Test fun `truncation does not split a surrogate pair at boundary`() {
        val line = "a".repeat(DIFF_LINE_MAX_UTF16_UNITS - 1) + "😀" + "tail"
        val displayed = truncateDiffLine(line)
        assertEquals("a".repeat(DIFF_LINE_MAX_UTF16_UNITS - 1) + "… +6 chars", displayed)
        assertTrue(displayed.none(Char::isSurrogate))
    }

    @Test fun `very long line is bounded while mixed line stats use original content`() {
        val longLine = "+" + "x".repeat(20_000)
        val diff = "--- a\n+++ b\n$longLine\n-kept\n"
        val displayed = truncateDiffLine(longLine)
        assertTrue(displayed.length < DIFF_LINE_MAX_UTF16_UNITS + 32)
        assertEquals(1, parseDiffStats(diff).additions)
        assertEquals(1, parseDiffStats(diff).deletions)
        assertEquals(20_001, longLine.length)
    }
}
