package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import kotlinx.coroutines.CancellationException
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.isOmitted
import me.rerere.document.EpubParser
import me.rerere.document.EpubSection
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

internal fun shouldUseVisualTextPdf(provider: ProviderSetting?, model: Model): Boolean {
    val google = provider as? ProviderSetting.Google ?: return false
    return !google.vertexAI &&
        (google.useNativeFileUpload || google.useInlineFileUpload) &&
        google.compressLongTextAsVisualPdf &&
        ModelRegistry.GEMINI_4.match(model.modelId)
}

internal fun UIMessagePart.Document.isVisualBookCandidateFormat(): Boolean =
    !isOmitted() && (
        fileName.endsWith(".txt", ignoreCase = true) ||
            fileName.endsWith(".epub", ignoreCase = true) ||
            mime.equals("text/plain", ignoreCase = true) ||
            mime.equals("application/epub+zip", ignoreCase = true)
        )

/**
 * Renders long TXT/EPUB books (>=[MIN_SOURCE_CHARS] chars) into compact dual-column PDFs for Gemini 4's
 * `PAGE_IMAGE` document pipeline, paired with a zero-OOM random-access page text store (`pages.dat` +
 * `page_offsets.bin`) and a compact chapter-to-page Table of Contents.
 *
 * Original attachments in the conversation database remain completely untouched.
 */
internal object VisualTextPdfConverter {
    const val MIN_SOURCE_CHARS = 200_000
    const val MAX_SOURCE_BYTES = 32L * 1024 * 1024
    const val MAX_PAGES_PER_TOOL_CALL = 3
    private const val MAX_PAGE_TOOL_CHARS = 6_000

    // 500 pages/volume keeps each vector PDF around ~2.5-4.5 MB, safely below both
    // GoogleFileManager's 15 MB inlineData limit and Gemini's 1,000-page / 50 MB PDF limit.
    private const val MAX_PAGES_PER_FILE = 500

    // Android PdfDocument Canvas uses TOP-DOWN coordinates: (0, 0) is top-left, Y increases downward.
    private const val PAGE_WIDTH = 612
    private const val PAGE_HEIGHT = 792
    private const val MARGIN_X = 20f
    private const val HEADER_BASELINE_Y = 23f
    private const val HEADER_RULE_Y = 31f
    private const val BODY_TOP_Y = 38f
    private const val BODY_BOTTOM_Y = 774f
    private const val BODY_FONT_SIZE = 11.2f
    private const val HEADING_FONT_SIZE = 11.8f
    private const val LINE_HEIGHT = 15.0f
    private const val COLUMN_GAP = 20f
    private const val COLUMNS = 2
    private const val MAX_TOC_PROMPT_ENTRIES = 160
    private const val LAYOUT_VERSION = "dual-column-topdown-v2"

    private val chapterHeadingRegex = Regex(
        "^(?:" +
            "第[0-9零〇一二三四五六七八九十百千万两]+[章节回卷集部篇幕](?:$|\\s+.*|[：:、，·—\\-（(【\\[].*)" +
            "|卷[0-9零〇一二三四五六七八九十百千万两]+(?:$|\\s+.*|[：:、，·—\\-].*)" +
            "|(?:序章|序幕|楔子|引子|前言|尾声|终章|后记|番外|完本感言)(?:$|\\s+.*|[：:、，·—\\-（(].*)" +
            "|(?:Chapter|CHAPTER|Part|PART)\\s+[0-9IVXLCDM]+(?:$|[\\s.:：\\-].*)" +
            "|[0-9]{1,4}[.、]\\s*\\S.*" +
            ")$"
    )
    private val chapterPrefixRegex = Regex(
        "^(第[0-9零〇一二三四五六七八九十百千万两]+[章节回卷集部篇幕]|(?:Chapter|CHAPTER)\\s+\\d+|序章|序幕|楔子|尾声|终章|番外)"
    )

    data class Result(
        val bookId: String,
        val pdfFiles: List<File>,
        val pageCount: Int,
        val charCount: Int,
        val tocSummary: String,
    )

    private data class Line(
        val text: String,
        val chapter: String,
        val isHeading: Boolean = false,
    )

    private data class TocEntry(
        val page: Int,
        val title: String,
    )

    /**
     * Fast pre-check without parsing the full book when cached or clearly out of bounds.
     * Used before [convert] so non-qualifying short TXT/EPUB files are never hoisted out of their turn.
     */
    fun isDefinitelyIneligible(context: Context, document: UIMessagePart.Document): Boolean {
        if (!document.isVisualBookCandidateFormat()) return true
        val source = sourceFile(document.url) ?: return true
        if (!source.isFile || source.length() > MAX_SOURCE_BYTES) return true
        val isEpub = isEpubDocument(document.fileName, document.mime)
        // Even pure 1-byte ASCII cannot reach MIN_SOURCE_CHARS if byte size is smaller.
        if (!isEpub && source.length() < MIN_SOURCE_CHARS) return true
        val key = computeCacheKey(source)
        val dir = File(context.cacheDir, "visual_text_pdf/$key")
        return File(dir, "ineligible.marker").isFile
    }

    fun convert(
        context: Context,
        source: File,
        displayName: String,
        mime: String = "",
        onProgress: ((String) -> Unit)? = null,
    ): Result? {
        if (!source.isFile || source.length() > MAX_SOURCE_BYTES) return null
        val isEpub = isEpubDocument(displayName, mime)
        if (!isEpub && source.length() < MIN_SOURCE_CHARS) return null

        val cacheKey = computeCacheKey(source)
        val outputDir = File(context.cacheDir, "visual_text_pdf/$cacheKey")
        val ineligibleMarker = File(outputDir, "ineligible.marker")
        if (ineligibleMarker.isFile) return null

        val metaFile = File(outputDir, "meta.json")
        val pagesFile = File(outputDir, "pages.dat")
        val offsetsFile = File(outputDir, "page_offsets.bin")
        if (metaFile.isFile && pagesFile.isFile && offsetsFile.isFile) {
            val cached = loadCachedResult(cacheKey, outputDir, metaFile, offsetsFile)
            if (cached != null) return cached
        }

        onProgress?.invoke("正在解析书籍文本：$displayName...")
        val sections: List<EpubSection> = try {
            if (isEpub) {
                EpubParser.parsePlainSections(source)
            } else {
                val rawText = source.readText(Charsets.UTF_8).removePrefix("\uFEFF")
                listOf(EpubSection(title = null, text = rawText))
            }
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            throw IllegalStateException("读取长文本附件失败：${error.message}", error)
        }

        val totalChars = sections.sumOf { it.text.length }
        outputDir.deleteRecursively()
        if (!outputDir.mkdirs() && !outputDir.isDirectory) return null
        pruneOldCache(File(context.cacheDir, "visual_text_pdf"), keepDir = outputDir)

        if (totalChars < MIN_SOURCE_CHARS) {
            runCatching { ineligibleMarker.writeText(totalChars.toString()) }
            return null
        }

        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = BODY_FONT_SIZE
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val headingPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = HEADING_FONT_SIZE
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 10.4f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val headerRulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.DKGRAY
            strokeWidth = 0.7f
        }
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFB8B8B8.toInt()
            strokeWidth = 0.6f
        }

        val columnWidth = (PAGE_WIDTH - 2 * MARGIN_X - COLUMN_GAP) / COLUMNS
        val columnWidthInt = columnWidth.toInt().coerceAtLeast(100)
        val rowsPerColumn = ((BODY_BOTTOM_Y - BODY_TOP_Y) / LINE_HEIGHT).toInt().coerceAtLeast(10)
        val maxLinesPerPage = rowsPerColumn * COLUMNS
        val bodyBaselineOffset = -bodyPaint.fontMetrics.ascent
        val headingBaselineOffset = -headingPaint.fontMetrics.ascent
        val dividerX = MARGIN_X + columnWidth + COLUMN_GAP / 2f
        val maxHeaderWidth = PAGE_WIDTH - 2 * MARGIN_X

        val generatedFiles = mutableListOf<File>()
        val tocEntries = mutableListOf<TocEntry>()
        var lastRecordedTocTitle: String? = null
        var pageCount = 0
        var pdf: PdfDocument? = null
        var pagesInCurrentPdf = 0
        var currentFile: File? = null
        var pageLines = mutableListOf<Line>()
        var currentChapter = "开头"
        var pageFallbackChapter = currentChapter
        var currentByteOffset = 0L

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

        try {
            BufferedOutputStream(FileOutputStream(pagesFile)).use { pagesOut ->
                DataOutputStream(BufferedOutputStream(FileOutputStream(offsetsFile))).use { offsetsOut ->

                    fun writePage(lines: List<Line>) {
                        if (pdf == null || pagesInCurrentPdf >= MAX_PAGES_PER_FILE) {
                            finishPdf()
                            beginPdf()
                        }
                        val document = pdf ?: return
                        val pageNumber = pageCount + 1
                        if (pageNumber == 1 || pageNumber % 30 == 0) {
                            onProgress?.invoke("正在排版视觉书页：$displayName（第 $pageNumber 页）...")
                        }

                        val pageInfo = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageNumber).create()
                        val page = document.startPage(pageInfo)
                        val canvas = page.canvas

                        val nonBlank = lines.filter { it.text.isNotBlank() }
                        val firstChap = nonBlank.firstOrNull()?.chapter ?: pageFallbackChapter
                        val lastChap = nonBlank.lastOrNull()?.chapter ?: firstChap
                        val rawChapLabel = if (firstChap == lastChap) {
                            firstChap
                        } else {
                            "${compactChapterTag(firstChap)} → $lastChap"
                        }
                        val prefix = "【P.%04d | ".format(pageNumber)
                        val suffix = "】"
                        val availForChap = (maxHeaderWidth - headerPaint.measureText(prefix + suffix)).coerceAtLeast(60f)
                        val clippedChap = TextUtils.ellipsize(
                            rawChapLabel,
                            headerPaint,
                            availForChap,
                            TextUtils.TruncateAt.END,
                        ).toString()

                        canvas.drawText(prefix + clippedChap + suffix, MARGIN_X, HEADER_BASELINE_Y, headerPaint)
                        canvas.drawLine(MARGIN_X, HEADER_RULE_Y, PAGE_WIDTH - MARGIN_X, HEADER_RULE_Y, headerRulePaint)
                        canvas.drawLine(dividerX, BODY_TOP_Y, dividerX, BODY_BOTTOM_Y, dividerPaint)

                        lines.forEachIndexed { index, line ->
                            if (line.text.isNotEmpty()) {
                                val column = index / rowsPerColumn
                                val row = index % rowsPerColumn
                                val x = MARGIN_X + column * (columnWidth + COLUMN_GAP)
                                val rowTop = BODY_TOP_Y + row * LINE_HEIGHT
                                val paint = if (line.isHeading) headingPaint else bodyPaint
                                val baseline = rowTop + if (line.isHeading) headingBaselineOffset else bodyBaselineOffset
                                canvas.drawText(line.text, x, baseline, paint)
                            }
                        }
                        document.finishPage(page)

                        val pagePlainBytes = lines.joinToString("\n") { it.text }.toByteArray(Charsets.UTF_8)
                        pagesOut.write(pagePlainBytes)
                        offsetsOut.writeLong(currentByteOffset)
                        offsetsOut.writeInt(pagePlainBytes.size)
                        currentByteOffset += pagePlainBytes.size

                        pageCount++
                        pagesInCurrentPdf++
                        pageFallbackChapter = lastChap
                    }

                    fun flushPage() {
                        if (pageLines.isNotEmpty()) {
                            writePage(pageLines)
                            pageLines = mutableListOf()
                        }
                    }

                    fun currentUpcomingPageNumber(): Int =
                        if (pageLines.size >= maxLinesPerPage) pageCount + 2 else pageCount + 1

                    fun recordChapterHeading(title: String) {
                        currentChapter = title
                        if (title != lastRecordedTocTitle) {
                            tocEntries += TocEntry(page = currentUpcomingPageNumber(), title = title)
                            lastRecordedTocTitle = title
                        }
                    }

                    fun appendLine(textLine: String, chapter: String, isHeading: Boolean = false) {
                        if (pageLines.size >= maxLinesPerPage) flushPage()
                        if (pageLines.isEmpty() && textLine.isEmpty()) return
                        if (pageLines.isEmpty()) pageFallbackChapter = chapter
                        pageLines += Line(textLine, chapter, isHeading)
                    }

                    fun wrapAndAppend(textToWrap: String, paint: TextPaint, chapter: String, isHeading: Boolean) {
                        val layout = StaticLayout.Builder
                            .obtain(textToWrap, 0, textToWrap.length, paint, columnWidthInt)
                            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                            .setIncludePad(false)
                            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                            .build()
                        for (i in 0 until layout.lineCount) {
                            val start = layout.getLineStart(i)
                            val end = layout.getLineEnd(i)
                            val slice = textToWrap.substring(start, end).trimEnd('\r', '\n')
                            if (slice.isNotEmpty()) {
                                appendLine(slice, chapter, isHeading = isHeading)
                            }
                        }
                    }

                    sections.forEach { section ->
                        var previousParagraphWasNonEmpty = false
                        var sectionHeadingEmitted = false
                        val explicitTitle = section.title?.trim()?.takeIf { it.isNotEmpty() }

                        if (explicitTitle != null) {
                            // Pad out bottom-of-column orphan slot so a heading is never stranded on the last 2 rows
                            val rowInCol = pageLines.size % rowsPerColumn
                            if (rowInCol >= rowsPerColumn - 2) {
                                repeat(rowsPerColumn - rowInCol) { appendLine("", currentChapter) }
                            } else if (rowInCol > 0 && pageLines.lastOrNull()?.text?.isNotEmpty() == true) {
                                appendLine("", currentChapter)
                            }
                            recordChapterHeading(explicitTitle)
                            wrapAndAppend(explicitTitle, headingPaint, currentChapter, isHeading = true)
                            sectionHeadingEmitted = true
                        }

                        section.text.lineSequence().forEach { sourceLine ->
                            val paragraph = sourceLine.trimEnd('\r').trim()
                            if (paragraph.isEmpty()) {
                                if (previousParagraphWasNonEmpty) {
                                    val rowInCol = pageLines.size % rowsPerColumn
                                    if (rowInCol in 1 until rowsPerColumn - 1 &&
                                        pageLines.lastOrNull()?.text?.isNotEmpty() == true
                                    ) {
                                        appendLine("", currentChapter)
                                    }
                                }
                                previousParagraphWasNonEmpty = false
                                return@forEach
                            }

                            val normalized = paragraph.replace('\t', ' ').trim()
                            // Skip duplicating the exact title line right at the start of an EPUB section
                            if (sectionHeadingEmitted && explicitTitle != null && normalized == explicitTitle) {
                                sectionHeadingEmitted = false
                                return@forEach
                            }
                            sectionHeadingEmitted = false

                            val isDetectedHeading = isChapterHeadingLine(normalized)
                            if (isDetectedHeading) {
                                val rowInCol = pageLines.size % rowsPerColumn
                                if (rowInCol >= rowsPerColumn - 2) {
                                    repeat(rowsPerColumn - rowInCol) { appendLine("", currentChapter) }
                                } else if (rowInCol > 0 && pageLines.lastOrNull()?.text?.isNotEmpty() == true) {
                                    appendLine("", currentChapter)
                                }
                                recordChapterHeading(normalized)
                                wrapAndAppend(normalized, headingPaint, currentChapter, isHeading = true)
                            } else {
                                wrapAndAppend("　　$normalized", bodyPaint, currentChapter, isHeading = false)
                            }
                            previousParagraphWasNonEmpty = true
                        }
                    }

                    flushPage()
                    finishPdf()
                }
            }

            if (generatedFiles.isEmpty() || pageCount == 0) {
                outputDir.deleteRecursively()
                return null
            }

            val tocSummary = buildCompactTocSummary(tocEntries, pageCount)
            val metaJson = JSONObject()
                .put("pageCount", pageCount)
                .put("charCount", totalChars)
                .put("tocSummary", tocSummary)
            metaFile.writeText(metaJson.toString())

            return Result(
                bookId = cacheKey,
                pdfFiles = generatedFiles,
                pageCount = pageCount,
                charCount = totalChars,
                tocSummary = tocSummary,
            )
        } catch (error: Throwable) {
            pdf?.close()
            outputDir.deleteRecursively()
            if (error is CancellationException) throw error
            throw error
        }
    }

    /**
     * Random-access page reader supporting 1..[MAX_PAGES_PER_TOOL_CALL] consecutive pages per call,
     * reading only the target slice bytes without loading the full book into memory.
     */
    fun readPages(
        context: Context,
        bookId: String,
        startPage: Int,
        endPage: Int? = null,
    ): String = readPagesInRoot(
        rootDir = File(context.cacheDir, "visual_text_pdf"),
        bookId = bookId,
        startPage = startPage,
        endPage = endPage,
    )

    internal fun readPagesInRoot(
        rootDir: File,
        bookId: String,
        startPage: Int,
        endPage: Int? = null,
    ): String {
        if (!bookId.matches(Regex("[a-f0-9]{64}"))) return "Invalid book_id."
        val dir = File(rootDir, bookId)
        val pagesFile = File(dir, "pages.dat")
        val offsetsFile = File(dir, "page_offsets.bin")
        if (!pagesFile.isFile || !offsetsFile.isFile) {
            return "Book page index is no longer available in cache; send a new message with the book attached."
        }

        return runCatching {
            val totalPages = (offsetsFile.length() / 12L).toInt()
            if (totalPages <= 0) return "Book page index is empty."
            if (startPage !in 1..totalPages) {
                return "Page $startPage is out of range (valid pages: 1..$totalPages)."
            }
            val clampedEnd = (endPage ?: startPage)
                .coerceAtLeast(startPage)
                .coerceAtMost(minOf(totalPages, startPage + MAX_PAGES_PER_TOOL_CALL - 1))

            val out = StringBuilder()
            RandomAccessFile(offsetsFile, "r").use { idxRaf ->
                RandomAccessFile(pagesFile, "r").use { dataRaf ->
                    for (p in startPage..clampedEnd) {
                        idxRaf.seek((p - 1).toLong() * 12L)
                        val offset = idxRaf.readLong()
                        val length = idxRaf.readInt()
                        if (length < 0 || offset < 0L || offset + length > dataRaf.length()) {
                            return "Corrupted page offset for page $p."
                        }
                        val buf = ByteArray(length)
                        dataRaf.seek(offset)
                        dataRaf.readFully(buf)
                        val pageText = String(buf, Charsets.UTF_8)
                        if (out.isNotEmpty()) out.append("\n\n")
                        out.append("[P.%04d / Total %d]\n".format(p, totalPages))
                        out.append(pageText)
                        if (out.length >= MAX_PAGE_TOOL_CHARS) break
                    }
                }
            }
            if (out.length > MAX_PAGE_TOOL_CHARS) {
                out.substring(0, MAX_PAGE_TOOL_CHARS) + "\n...[truncated]"
            } else {
                out.toString()
            }
        }.getOrElse { error ->
            "Failed to read page $startPage: ${error.message ?: "unknown error"}"
        }
    }

    fun sourceFile(url: String): File? = runCatching {
        val uri = Uri.parse(url)
        if (uri.scheme != "file") null else uri.path?.let(::File)
    }.getOrNull()

    private fun isEpubDocument(fileName: String, mime: String): Boolean =
        fileName.endsWith(".epub", ignoreCase = true) ||
            mime.equals("application/epub+zip", ignoreCase = true)

    private fun isChapterHeadingLine(line: String): Boolean {
        if (line.length > 54) return false
        if (line.endsWith("。") || line.endsWith("；") || line.endsWith("，")) return false
        return chapterHeadingRegex.matches(line)
    }

    private fun compactChapterTag(title: String): String =
        chapterPrefixRegex.find(title)?.value ?: title.take(12)

    private fun buildCompactTocSummary(entries: List<TocEntry>, totalPages: Int): String {
        if (entries.isEmpty()) return ""
        val selected = if (entries.size <= MAX_TOC_PROMPT_ENTRIES) {
            entries
        } else {
            val step = (entries.size.toDouble() / (MAX_TOC_PROMPT_ENTRIES - 1)).coerceAtLeast(1.0)
            buildList {
                var i = 0.0
                while (i.toInt() < entries.size - 1 && size < MAX_TOC_PROMPT_ENTRIES - 1) {
                    add(entries[i.toInt()])
                    i += step
                }
                add(entries.last())
            }.distinctBy { it.page to it.title }
        }
        val sampledNote = if (selected.size < entries.size) {
            " (sampled ${selected.size} of ${entries.size} chapters across P.0001..P.%04d)".format(totalPages)
        } else {
            " (${entries.size} chapters, P.0001..P.%04d)".format(totalPages)
        }
        val items = selected.joinToString(" | ") { entry ->
            "P.%04d %s".format(entry.page, entry.title.take(28))
        }
        return "Table of Contents$sampledNote:\n$items"
    }

    private fun computeCacheKey(source: File): String = sha256(
        "${source.absolutePath}|${source.lastModified()}|${source.length()}|$LAYOUT_VERSION".toByteArray()
    )

    private fun loadCachedResult(
        cacheKey: String,
        outputDir: File,
        metaFile: File,
        offsetsFile: File,
    ): Result? = runCatching {
        val files = outputDir.listFiles()
            ?.filter { it.name.endsWith(".pdf") && it.isFile && it.length() > 0L }
            ?.sortedBy { it.name }
            .orEmpty()
        if (files.isEmpty()) return null
        val meta = JSONObject(metaFile.readText())
        val pageCount = meta.optInt("pageCount", -1)
        val charCount = meta.optInt("charCount", 0)
        val tocSummary = meta.optString("tocSummary", "")
        if (pageCount <= 0 || offsetsFile.length() != pageCount.toLong() * 12L) return null
        Result(
            bookId = cacheKey,
            pdfFiles = files,
            pageCount = pageCount,
            charCount = charCount,
            tocSummary = tocSummary,
        )
    }.getOrNull()

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun pruneOldCache(root: File, keepDir: File) {
        val cutoff = System.currentTimeMillis() - 14L * 24 * 60 * 60 * 1000
        root.listFiles()?.filter { it != keepDir && it.isDirectory && it.lastModified() < cutoff }
            ?.forEach(File::deleteRecursively)
    }
}
