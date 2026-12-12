package me.rerere.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubParserTest {

    @Test
    fun `resolveZipPath normalizes fragments, parent segments, and percent-encoded CJK paths`() {
        assertEquals(
            "OEBPS/Text/第1章.xhtml",
            EpubParser.resolveZipPath("OEBPS/Toc", "../Text/%E7%AC%AC1%E7%AB%A0.xhtml#section-2"),
        )
        assertEquals(
            "OEBPS/ch01.xhtml",
            EpubParser.resolveZipPath("OEBPS", "./ch01.xhtml?ver=1"),
        )
    }

    @Test
    fun `isMeaningfulTitle rejects generic file names and blank placeholders`() {
        assertTrue(EpubParser.isMeaningfulTitle("序幕 雾中审判"))
        assertFalse(EpubParser.isMeaningfulTitle("Untitled"))
        assertFalse(EpubParser.isMeaningfulTitle("chapter01.xhtml"))
        assertFalse(EpubParser.isMeaningfulTitle("   "))
    }
}
