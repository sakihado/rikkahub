package me.rerere.rikkahub.utils

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatUtilTest {
    @Test
    fun `allows agc camera configs as text documents`() {
        assertTrue(isAllowedFileType("camera-config.agc", "application/octet-stream"))
        assertTrue(isAllowedFileType("CAMERA-CONFIG.AGC", "application/octet-stream"))
    }

    @Test
    fun `allows video audio and raster image formats while rejecting svg and unknown binaries`() {
        assertTrue(isAllowedFileType("clip.mp4", "video/mp4"))
        assertTrue(isAllowedFileType("clip.mkv", "application/octet-stream"))
        assertTrue(isAllowedFileType("screen.mov", "video/quicktime"))
        assertTrue(isAllowedFileType("voice.m4a", "audio/mp4"))
        assertTrue(isAllowedFileType("page.png", "image/png"))

        assertFalse(isAllowedFileType("vector.svg", "image/svg+xml"))
        assertFalse(isAllowedFileType("archive.unknown", "application/octet-stream"))
        assertFalse(isAllowedFileType("installer.exe", "application/octet-stream"))
    }

    @Test
    fun `buildPickedAttachmentPart routes media types and protects ts source files from video_mp2t`() {
        val videoPart = buildPickedAttachmentPart("file:///tmp/1.mp4", "demo.mp4", "application/octet-stream")
        assertTrue(videoPart is UIMessagePart.Video)

        val audioPart = buildPickedAttachmentPart("file:///tmp/2.flac", "bgm.flac", "audio/flac")
        assertTrue(audioPart is UIMessagePart.Audio)

        val imagePart = buildPickedAttachmentPart("file:///tmp/3.png", "scan.png", "image/png")
        assertTrue(imagePart is UIMessagePart.Image)

        val tsCodePart = buildPickedAttachmentPart("file:///tmp/4.ts", "index.ts", "video/mp2t")
        assertTrue(tsCodePart is UIMessagePart.Document)
        assertEquals("text/plain", (tsCodePart as UIMessagePart.Document).mime)

        val pdfPart = buildPickedAttachmentPart("file:///tmp/5.pdf", "book.pdf", "application/pdf")
        assertTrue(pdfPart is UIMessagePart.Document)
        assertEquals("application/pdf", (pdfPart as UIMessagePart.Document).mime)
    }
}
