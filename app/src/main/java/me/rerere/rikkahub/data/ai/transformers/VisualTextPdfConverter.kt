package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import kotlinx.coroutines.CancellationException
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ModelRegistry
import me.rerere.document.EpubParser
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject


internal fun shouldUseVisualTextPdf(provider: ProviderSetting?, model: Model): Boolean {
    val google = provider as? ProviderSetting.Google ?: return false
    return !google.vertexAI &&
        !google.useInteractionsApi &&
        google.useNativeFileUpload &&
        google.compressLongTextAsVisualPdf &&
        ModelRegistry.GEMINI_4.match(model.modelId)
}

/**
 * Renders long TXT/EPUB novels into searchable-by-page visual PDFs for Gemini's document image path.
 *
 * The original text remains untouched in the conversation. The generated files live in cacheDir and
 * are regenerated deterministically from source path, mtime and length.
 */
internal object VisualTextPdfConverter {
    const val MIN_SOURCE_CHARS = 100_000
    const val MAX_SOURCE_BYTES = 32L * 1024 * 1024
    private const val MAX_PAGES_PER_FILE = 800
    private const val PAGE_WIDTH = 612
    private const val PAGE_HEIGHT = 792
    private const val MARGIN_X = 24f
    private const val HEADER_BASELINE = 771f
    private const val BODY_TOP = 744f
    private const val BODY_BOTTOM = 30f
    private const val FONT_SIZE = 11.2f
    private const val LINE_HEIGHT = 15.0f
    private const val COLUMN_GAP = 22f
    private const val COLUMNS = 2
    private const val LAYOUT_VERSION = "dual-column-v1"
    private const val MAX_PAGE_TOOL_CHARS = 6_000

    private val chapterPattern = Regex("^第[0-9零〇一二三四五六七八九十百千万两]+章(?:\\s*.*)?$")

    data class Result(
        val bookId: String,
        val pdfFiles: List<File>,
        val pageCount: Int,
    )

    fun convert(context: Context, source: File, displayName: String): Result? {
        if (!source.isFile || source.length() > MAX_SOURCE_BYTES) return null
        val text = try {
            when {
                displayName.endsWith(".epub", ignoreCase = true) -> EpubParser.parse(source)
                else -> source.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            }
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            throw IllegalStateException("Failed to read long text attachment: ${error.message}", error)
        }
        if (text.length < MIN_SOURCE_CHARS) return null

        val cacheKey = sha256(
            "${source.absolutePath}|${source.lastModified()}|${source.length()}|$LAYOUT_VERSION".toByteArray()
        )
        val outputDir = File(context.cacheDir, "visual_text_pdf/$cacheKey")
        val expectedCountFile = File(outputDir, "page_count.txt")
        val pageTextIndex = File(outputDir, "page_texts.json")
        if (expectedCountFile.isFile && pageTextIndex.isFile) {
            val files = outputDir.listFiles()
                ?.filter { it.name.endsWith(".pdf") && it.isFile }
                ?.sortedBy { it.name }
                .orEmpty()
            val pageCount = expectedCountFile.readText().toIntOrNull()
            if (files.isNotEmpty() && pageCount != null && files.all { it.length() > 0 }) {
                return Result(cacheKey, files, pageCount)
            }
        }

        outputDir.deleteRecursively()
        if (!outputDir.mkdirs() && !outputDir.isDirectory) return null
        pruneOldCache(File(context.cacheDir, "visual_text_pdf"), keepDir = outputDir)

        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.BLACK
            textSize = FONT_SIZE
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.BLACK
            textSize = 10.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val columnWidth = (PAGE_WIDTH - 2 * MARGIN_X - COLUMN_GAP) / COLUMNS
        val rowsPerColumn = ((BODY_TOP - BODY_BOTTOM) / LINE_HEIGHT).toInt()
        val maxLinesPerPage = rowsPerColumn * COLUMNS
        val generatedFiles = mutableListOf<File>()
        var pageCount = 0
        val pageTexts = mutableListOf<String>()
        var pdf: PdfDocument? = null
        var pagesInCurrentPdf = 0
        var currentFile: File? = null
        var pageLines = mutableListOf<Line>()
        var currentChapter = "正文"
        var pageChapter = currentChapter
        var previousParagraphWasNonEmpty = false

        fun beginPdf() {
            val index = generatedFiles.size + 1
            val baseName = displayName.substringBeforeLast('.', displayName).ifBlank { "book" }
                .replace(Regex("[^\\p{L}\\p{N}._-]"), "_")
                .take(80)
            currentFile = File(outputDir, "%s-part%02d.pdf".format(baseName, index))
            pdf = PdfDocument()
            pagesInCurrentPdf = 0
        }

        fun finishPdf() {
            val document = pdf ?: return
            val file = currentFile ?: return
            FileOutputStream(file).use(document::writeTo)
            document.close()
            generatedFiles += file
            pdf = null
            currentFile = null
        }

        fun writePage(lines: List<Line>) {
            if (pdf == null || pagesInCurrentPdf >= MAX_PAGES_PER_FILE) {
                finishPdf()
                beginPdf()
            }
            val document = pdf ?: return
            val pageNumber = pageCount + 1
            val pageInfo = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageNumber).create()
            val page = document.startPage(pageInfo)
            val canvas = page.canvas
            val chapterLabel = lines.firstOrNull { it.text.isNotBlank() }?.chapter ?: pageChapter
            canvas.drawText("【P.%04d | %s】".format(pageNumber, chapterLabel.take(36)), MARGIN_X, HEADER_BASELINE, headerPaint)
            canvas.drawLine(MARGIN_X, 758f, PAGE_WIDTH - MARGIN_X, 758f, headerPaint)
            val dividerX = MARGIN_X + columnWidth + COLUMN_GAP / 2f
            val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFB8B8B8.toInt()
                strokeWidth = 0.6f
            }
            canvas.drawLine(dividerX, BODY_TOP + 4f, dividerX, BODY_BOTTOM - 2f, dividerPaint)

            lines.forEachIndexed { index, line ->
                if (line.text.isNotEmpty()) {
                    val column = index / rowsPerColumn
                    val row = index % rowsPerColumn
                    val x = MARGIN_X + column * (columnWidth + COLUMN_GAP)
                    val baseline = BODY_TOP - row * LINE_HEIGHT
                    canvas.drawText(line.text, x, baseline, bodyPaint)
                }
            }
            document.finishPage(page)
            pageTexts += lines.joinToString("\n") { it.text }
            pageCount++
            pagesInCurrentPdf++
            pageChapter = currentChapter
        }

        fun flushPage() {
            if (pageLines.isNotEmpty()) {
                writePage(pageLines)
                pageLines = mutableListOf()
            }
        }

        fun appendLine(textLine: String, chapter: String) {
            if (pageLines.size >= maxLinesPerPage) flushPage()
            if (pageLines.isEmpty()) pageChapter = chapter
            pageLines += Line(textLine, chapter)
        }

        try {
            text.lineSequence().forEach { sourceLine ->
                val paragraph = sourceLine.trimEnd('\r').trim()
                if (paragraph.isEmpty()) {
                    if (previousParagraphWasNonEmpty && pageLines.size < maxLinesPerPage - 1) {
                        appendLine("", currentChapter)
                    }
                    previousParagraphWasNonEmpty = false
                    return@forEach
                }

                val normalized = paragraph.replace('\t', ' ').trim()
                if (chapterPattern.matches(normalized)) currentChapter = normalized
                val indented = if (chapterPattern.matches(normalized)) normalized else "　　$normalized"
                var start = 0
                while (start < indented.length) {
                    val count = bodyPaint.breakText(
                        indented,
                        start,
                        indented.length,
                        true,
                        columnWidth,
                        null,
                    ).coerceAtLeast(1)
                    appendLine(indented.substring(start, start + count), currentChapter)
                    start += count
                }
                previousParagraphWasNonEmpty = true
            }
            flushPage()
            finishPdf()
            if (generatedFiles.isEmpty() || pageCount == 0) {
                outputDir.deleteRecursively()
                return null
            }
            expectedCountFile.writeText(pageCount.toString())
            val indexJson = JSONArray()
            pageTexts.forEach { pageText ->
                indexJson.put(JSONObject().put("text", pageText))
            }
            pageTextIndex.writeText(indexJson.toString())
            return Result(cacheKey, generatedFiles, pageCount)
        } catch (error: Throwable) {
            pdf?.close()
            outputDir.deleteRecursively()
            if (error is CancellationException) throw error
            throw error
        }
    }

    fun readPage(context: Context, bookId: String, page: Int): String {
        if (!bookId.matches(Regex("[a-f0-9]{64}"))) return "Invalid book id."
        if (page !in 1..100_000) return "Page must be between 1 and 100000."
        val indexFile = File(context.cacheDir, "visual_text_pdf/$bookId/page_texts.json")
        if (!indexFile.isFile) return "Book page index is no longer available; reattach the book and try again."
        return runCatching {
            val text = JSONArray(indexFile.readText()).optJSONObject(page - 1)?.optString("text")
                ?: return "Page $page does not exist in this book."
            "[P.%04d]\n%s".format(page, text).take(MAX_PAGE_TOOL_CHARS)
        }.getOrElse { "Failed to read page $page: ${it.message ?: "unknown error"}" }
    }

    fun sourceFile(url: String): File? = runCatching {
        val uri = Uri.parse(url)
        if (uri.scheme != "file") null else uri.path?.let(::File)
    }.getOrNull()

    private data class Line(val text: String, val chapter: String)

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun pruneOldCache(root: File, keepDir: File) {
        val cutoff = System.currentTimeMillis() - 14L * 24 * 60 * 60 * 1000
        root.listFiles()?.filter { it != keepDir && it.isDirectory && it.lastModified() < cutoff }
            ?.forEach(File::deleteRecursively)
    }
}
