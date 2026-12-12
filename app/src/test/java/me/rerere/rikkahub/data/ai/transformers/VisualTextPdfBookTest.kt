package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.AttachmentBudgetMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

class VisualTextPdfBookTest {

    private val gemini4Neon = Model(modelId = "gemini-4-neon", displayName = "Gemini 4 Neon")
    private val gemini25Pro = Model(modelId = "gemini-2.5-pro", displayName = "Gemini 2.5 Pro")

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
}
