package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.provider.GoogleVisualBookMode
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.VisualBookMinChars
import me.rerere.ai.provider.VisualBookMode
import me.rerere.ai.ui.AttachmentBudgetMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import javax.imageio.ImageIO

class VisualTextPdfBookTest {

    private val gemini4Neon = Model(modelId = "gemini-4-neon", displayName = "Gemini 4 Neon")
    private val gemini25Pro = Model(modelId = "gemini-2.5-pro", displayName = "Gemini 2.5 Pro")
    private val gpt63Astra = Model(modelId = "gpt-6.3-astra", displayName = "GPT-6.3 Astra")
    private val claudeSonnet = Model(modelId = "claude-sonnet-4-6", displayName = "Claude Sonnet 4.6")

    @Test
    fun `shouldUseVisualTextPdf supports both native Files API and inline Base64 plus Interactions API`() {
        val nativeProvider = ProviderSetting.Google(
            useNativeFileUpload = true,
            useInlineFileUpload = false,
            compressLongTextAsVisualPdf = true,
        )
        assertTrue(shouldUseVisualTextPdf(nativeProvider, gemini4Neon))

        val inlineProxyProvider = ProviderSetting.Google(
            useNativeFileUpload = false,
            useInlineFileUpload = true,
            compressLongTextAsVisualPdf = true,
        )
        assertTrue(shouldUseVisualTextPdf(inlineProxyProvider, gemini4Neon))

        val interactionsProvider = ProviderSetting.Google(
            useInteractionsApi = true,
            useNativeFileUpload = true,
            compressLongTextAsVisualPdf = true,
        )
        assertTrue(shouldUseVisualTextPdf(interactionsProvider, gemini4Neon))

        val noUploadProvider = ProviderSetting.Google(
            useNativeFileUpload = false,
            useInlineFileUpload = false,
            compressLongTextAsVisualPdf = true,
        )
        assertFalse(shouldUseVisualTextPdf(noUploadProvider, gemini4Neon))
        assertFalse(shouldUseVisualTextPdf(nativeProvider.copy(vertexAI = true), gemini4Neon))
        assertFalse(shouldUseVisualTextPdf(nativeProvider, gemini25Pro))
    }

    @Test
    fun `resolveVisualBookSpec routes Google OpenAI and Claude modes to optimal profiles`() {
        // Google BITMAP_PDF works across Gemini 2.5 & 4 when file/inline upload is active, without Gemini-4-only pageImageLayer
        val googleBitmap = ProviderSetting.Google(
            useNativeFileUpload = false,
            useInlineFileUpload = true,
            visualBookMode = GoogleVisualBookMode.BITMAP_PDF,
        )
        val gBitmapSpec25 = resolveVisualBookSpec(googleBitmap, gemini25Pro)
        assertNotNull(gBitmapSpec25)
        assertEquals(VisualBookOutputFormat.BITMAP_PDF, gBitmapSpec25!!.profile.format)
        assertFalse(gBitmapSpec25.useGemini4PageImageLayer)
        assertNull(gBitmapSpec25.googleResolution)

        // Google IMAGE works even when PDF upload toggles are disabled
        val googleImage = ProviderSetting.Google(
            useNativeFileUpload = false,
            useInlineFileUpload = false,
            visualBookMode = GoogleVisualBookMode.IMAGE,
        )
        val gImgSpec = resolveVisualBookSpec(googleImage, gemini4Neon)
        assertNotNull(gImgSpec)
        assertEquals(VisualBookOutputFormat.PNG_IMAGES, gImgSpec!!.profile.format)
        assertEquals(3, gImgSpec.profile.columns)

        // OpenAI Responses API uses 1536x2048 4-column original; Chat Completions uses 768x2048 2-column high
        val oaiResponsesImg = ProviderSetting.OpenAI(useResponseApi = true, visualBookMode = VisualBookMode.IMAGE)
        val oaiRespSpec = resolveVisualBookSpec(oaiResponsesImg, gpt63Astra)!!
        assertEquals(1536, oaiRespSpec.profile.pageWidth)
        assertEquals(4, oaiRespSpec.profile.columns)
        assertEquals("original", oaiRespSpec.openAiDetail)

        val oaiChatImg = ProviderSetting.OpenAI(useResponseApi = false, visualBookMode = VisualBookMode.IMAGE)
        val oaiChatSpec = resolveVisualBookSpec(oaiChatImg, gpt63Astra)!!
        assertEquals(768, oaiChatSpec.profile.pageWidth)
        assertEquals(2, oaiChatSpec.profile.columns)
        assertEquals("high", oaiChatSpec.openAiDetail)

        val oaiBitmapPdf = ProviderSetting.OpenAI(
            visualBookMode = VisualBookMode.BITMAP_PDF,
            visualBookMinChars = VisualBookMinChars.CHARS_50K,
        )
        val oaiPdfSpec = resolveVisualBookSpec(oaiBitmapPdf, gpt63Astra)!!
        assertEquals(VisualBookOutputFormat.BITMAP_PDF, oaiPdfSpec.profile.format)
        assertEquals(2.5f, oaiPdfSpec.profile.pdfDpiScale)
        assertEquals(50_000, oaiPdfSpec.minSourceChars)
        // OpenAI renders at most 150 page images per single PDF file, so volumes must split well below 150 pages
        assertTrue(oaiPdfSpec.profile.maxPagesPerFile <= 120)

        // Claude BITMAP_PDF caps volumes at <=95 pages to stay under Anthropic's 100-page PDF block limit
        val claudePdf = ProviderSetting.Claude(visualBookMode = VisualBookMode.BITMAP_PDF)
        val claudeSpec = resolveVisualBookSpec(claudePdf, claudeSonnet)!!
        assertEquals(VisualBookOutputFormat.BITMAP_PDF, claudeSpec.profile.format)
        assertEquals(200_000, claudeSpec.minSourceChars)
        assertTrue(claudeSpec.profile.maxPagesPerFile <= 100)
    }

    @Test
    fun `computeCacheKey deduplicates identical file content across conversations while isolating output formats`() {
        val dir = Files.createTempDirectory("vtc-md5-test").toFile()
        try {
            val chat1Copy = File(dir, "11111111-aaaa-bbbb-cccc-000000000001.txt").apply {
                writeText("第一章 游廊审判\n林思之推开了囚室的门。".repeat(200))
                setLastModified(1_700_000_000_000L)
            }
            val chat2Copy = File(dir, "22222222-dddd-eeee-ffff-999999999999.txt").apply {
                writeText("第一章 游廊审判\n林思之推开了囚室的门。".repeat(200))
                setLastModified(1_750_000_999_000L)
            }
            val editedCopy = File(dir, "33333333.txt").apply {
                writeText("第一章 游廊审判\n林思之推开了囚室的门。".repeat(200) + "\n尾声")
            }

            assertEquals(
                VisualTextPdfConverter.computeSourceMd5(chat1Copy),
                VisualTextPdfConverter.computeSourceMd5(chat2Copy),
            )

            // Identical content in different conversations / paths / timestamps shares exact cache key
            val k1OpenAiPdf = VisualTextPdfConverter.computeCacheKey(chat1Copy, VisualBookProfiles.OPENAI_BITMAP_PDF_1152x1536)
            val k2OpenAiPdf = VisualTextPdfConverter.computeCacheKey(chat2Copy, VisualBookProfiles.OPENAI_BITMAP_PDF_1152x1536)
            assertEquals(k1OpenAiPdf, k2OpenAiPdf)

            // Different target output formats / layouts / volume splits must NEVER collide
            val kGoogleVector = VisualTextPdfConverter.computeCacheKey(chat1Copy, VisualBookProfiles.GOOGLE_VECTOR_PDF)
            val kGoogleBitmap = VisualTextPdfConverter.computeCacheKey(chat1Copy, VisualBookProfiles.GOOGLE_BITMAP_PDF)
            val kClaudePdf = VisualTextPdfConverter.computeCacheKey(chat1Copy, VisualBookProfiles.CLAUDE_BITMAP_PDF_1152x1536)
            val kOpenAiRespPng = VisualTextPdfConverter.computeCacheKey(chat1Copy, VisualBookProfiles.OPENAI_RESPONSES_PNG_1536x2048)
            val kOpenAiChatPng = VisualTextPdfConverter.computeCacheKey(chat1Copy, VisualBookProfiles.OPENAI_CHAT_PNG_768x2048)
            val kThreeColPng = VisualTextPdfConverter.computeCacheKey(chat1Copy, VisualBookProfiles.THREE_COL_PNG_1152)

            val distinctFormatKeys = setOf(
                k1OpenAiPdf,
                kGoogleVector,
                kGoogleBitmap,
                kClaudePdf,
                kOpenAiRespPng,
                kOpenAiChatPng,
                kThreeColPng,
            )
            assertEquals(7, distinctFormatKeys.size)

            // Modified file content produces a new cache key
            val kEdited = VisualTextPdfConverter.computeCacheKey(editedCopy, VisualBookProfiles.OPENAI_BITMAP_PDF_1152x1536)
            assertNotEquals(k1OpenAiPdf, kEdited)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `MonochromeBookEncoder encodes valid 1-bit PNG and zero-text-layer 180-DPI MediaBox PDF`() {
        val w = 10
        val h = 2
        val stride = (w + 7) ushr 3
        val packed = ByteArray(stride * h)

        val row0 = IntArray(w) { 0xFFFFFFFF.toInt() }
        row0[0] = 0xFF000000.toInt()
        row0[2] = 0xFF303030.toInt() // dark gray (<165) -> black
        MonochromeBookEncoder.packArgbRowTo1Bit(row0, w, packed, 0)

        val row1 = IntArray(w) { 0xFFFFFFFF.toInt() }
        row1[9] = 0xFF000000.toInt()
        MonochromeBookEncoder.packArgbRowTo1Bit(row1, w, packed, stride)

        val pngBytes = MonochromeBookEncoder.encode1BitPngFromPackedRows(w, h, packed)
        val decoded = ImageIO.read(ByteArrayInputStream(pngBytes))
        assertNotNull(decoded)
        assertEquals(w, decoded.width)
        assertEquals(h, decoded.height)
        assertEquals(0, decoded.getRGB(0, 0) and 0xFF)
        assertEquals(255, decoded.getRGB(1, 0) and 0xFF)
        assertEquals(0, decoded.getRGB(2, 0) and 0xFF)
        assertEquals(255, decoded.getRGB(8, 1) and 0xFF)
        assertEquals(0, decoded.getRGB(9, 1) and 0xFF)

        val tmpPdf = Files.createTempFile("mono-book-", ".pdf").toFile()
        try {
            val largeW = 1152
            val largeH = 1536
            val largePacked = ByteArray(((largeW + 7) ushr 3) * largeH) { 0xFF.toByte() }
            StreamingBitmapPdfWriter(tmpPdf, dpiScale = 2.5f).use { writer ->
                writer.addPage(largeW, largeH, largePacked)
                writer.addPage(largeW, largeH, largePacked)
                assertEquals(2, writer.pageCount)
            }
            val ascii = String(tmpPdf.readBytes(), StandardCharsets.ISO_8859_1)
            assertTrue(ascii.startsWith("%PDF-1.4\n"))
            assertTrue(ascii.contains("/BitsPerComponent 1"))
            assertTrue(ascii.contains("/Filter /FlateDecode"))
            assertTrue(ascii.contains("/MediaBox [0 0 460.8 614.4]"))
            assertTrue(ascii.contains("/Count 2"))
            assertFalse(ascii.contains("/Font"))
        } finally {
            tmpPdf.delete()
        }
    }

    @Test
    fun `isVisualBookCandidateFormat excludes omitted attachments`() {
        val normalTxt = UIMessagePart.Document(
            url = "file:///tmp/novel.txt",
            fileName = "novel.txt",
            mime = "text/plain",
        )
        assertTrue(normalTxt.isVisualBookCandidateFormat())

        val omittedTxt = normalTxt.copy(
            metadata = AttachmentBudgetMetadata(omitted = true, omittedBytes = 1024L).toMetadata(),
        )
        assertFalse(omittedTxt.isVisualBookCandidateFormat())
    }

    @Test
    fun `readPagesInRoot reads exact 1 to 3 consecutive pages via random access offset table`() {
        val root = Files.createTempDirectory("vtc-index-test").toFile()
        try {
            val bookId = "a".repeat(64)
            val bookDir = File(root, bookId).apply { mkdirs() }
            val pagesFile = File(bookDir, "pages.dat")
            val offsetsFile = File(bookDir, "page_offsets.bin")

            val samplePages = listOf(
                "第1页：林思之看着大屏幕上的两行字。",
                "第2页：我现在的身份不是法律工作者，而是这十几个人的辩护人。",
                "第3页：但他们能不能活过后面的审判，就不好说了。",
                "第4页：白艳艳案与高建超案赔偿金额对比。",
                "第5页：第五页结尾内容。",
            )
            FileOutputStream(pagesFile).use { pagesOut ->
                DataOutputStream(FileOutputStream(offsetsFile)).use { idxOut ->
                    var offset = 0L
                    for (p in samplePages) {
                        val bytes = p.toByteArray(Charsets.UTF_8)
                        pagesOut.write(bytes)
                        idxOut.writeLong(offset)
                        idxOut.writeInt(bytes.size)
                        offset += bytes.size
                    }
                }
            }

            // Single page read
            val single = VisualTextPdfConverter.readPagesInRoot(root, bookId, startPage = 2)
            assertTrue(single.contains("[P.0002 / Total 5]"))
            assertTrue(single.contains("辩护人"))
            assertFalse(single.contains("第1页"))
            assertFalse(single.contains("第3页"))

            // Range read clamped to MAX_PAGES_PER_TOOL_CALL (3 pages: 2..4 even if endPage=5)
            val span = VisualTextPdfConverter.readPagesInRoot(root, bookId, startPage = 2, endPage = 5)
            assertTrue(span.contains("[P.0002 / Total 5]"))
            assertTrue(span.contains("[P.0003 / Total 5]"))
            assertTrue(span.contains("[P.0004 / Total 5]"))
            assertFalse(span.contains("[P.0005 / Total 5]"))

            // Out-of-range page reports total page range clearly
            val oob = VisualTextPdfConverter.readPagesInRoot(root, bookId, startPage = 9)
            assertTrue(oob.contains("1..5"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `buildVisualBookParts labels multi-volume PDFs sequentially for split OpenAI and Claude books`() {
        val dir = Files.createTempDirectory("vtc-parts-test").toFile()
        try {
            val vol1 = File(dir, "中文 book #01.pdf").apply { writeText("%PDF-1.4 vol1") }
            val vol2 = File(dir, "book-part02.pdf").apply { writeText("%PDF-1.4 vol2") }
            val result = VisualTextPdfConverter.Result(
                bookId = "b".repeat(64),
                outputFiles = listOf(vol1, vol2),
                format = VisualBookOutputFormat.BITMAP_PDF,
                pageCount = 215,
                charCount = 720_000,
                tocSummary = "Table of Contents (2 chapters, P.0001..P.0215):\nP.0001 第一章 | P.0180 终章",
            )
            val spec = VisualBookSpec(
                profile = VisualBookProfiles.OPENAI_BITMAP_PDF_1152x1536,
                minSourceChars = 50_000,
            )
            val parts = buildVisualBookParts("神的模仿犯1.txt", result, spec)
            assertEquals(3, parts.size)
            val intro = (parts[0] as UIMessagePart.Text).text
            assertTrue(intro.contains("215 PDF pages split across 2 sequential PDF volumes"))
            val doc1 = parts[1] as UIMessagePart.Document
            val doc2 = parts[2] as UIMessagePart.Document
            assertTrue(doc1.url.startsWith("file:///"))
            assertEquals(vol1, File(java.net.URI(doc1.url)))
            assertEquals("神的模仿犯1-part01of02.pdf", doc1.fileName)
            assertEquals("神的模仿犯1-part02of02.pdf", doc2.fileName)
        } finally {
            dir.deleteRecursively()
        }
    }
}
