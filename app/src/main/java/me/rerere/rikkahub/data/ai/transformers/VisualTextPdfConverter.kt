package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import kotlinx.coroutines.CancellationException
import me.rerere.document.EpubParser
import me.rerere.document.EpubSection
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Renders long TXT/EPUB books (>=[MIN_SOURCE_CHARS] chars) into compact multi-column visual book pages
 * (vector PDF, 1-bit zero-text-layer Flate PDF, or 1-bit monochrome PNG sheets), paired with a zero-OOM
 * random-access page text store (`pages.dat` + `page_offsets.bin`) and a chapter-to-page Table of Contents.
 *
 * Original attachments in the conversation database remain completely untouched.
 */
internal object VisualTextPdfConverter {
    const val DEFAULT_MIN_SOURCE_CHARS = DEFAULT_BOOK_THRESHOLD
    const val MIN_SOURCE_CHARS = DEFAULT_MIN_SOURCE_CHARS
    const val MAX_SOURCE_BYTES = 32L * 1024 * 1024
    const val MAX_PAGES_PER_TOOL_CALL = 3
    private const val MAX_PAGE_TOOL_CHARS = 16_000
    private const val MAX_TOC_PROMPT_ENTRIES = 160
    private const val MAX_MD5_MEMO_ENTRIES = 256

    private val sourceMd5Memo = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_MD5_MEMO_ENTRIES
    }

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
        val outputFiles: List<File>,
        val format: VisualBookOutputFormat,
        val pageCount: Int,
        val charCount: Int,
        val tocSummary: String,
    ) {
        val pdfFiles: List<File>
            get() = outputFiles
    }

    private data class Line(
        val text: String,
        val chapter: String,
        val isHeading: Boolean = false,
    )

    private data class TocEntry(
        val page: Int,
        val title: String,
    )

    fun convert(
        context: Context,
        source: File,
        displayName: String,
        mime: String = "",
        profile: VisualBookLayoutProfile = VisualBookProfiles.GOOGLE_VECTOR_PDF,
        minSourceChars: Int = DEFAULT_MIN_SOURCE_CHARS,
        onProgress: ((String) -> Unit)? = null,
    ): Result? {
        if (!source.isFile || source.length() > MAX_SOURCE_BYTES) return null
        val isEpub = isEpubDocument(displayName, mime)
        if (!isEpub && source.length() < minSourceChars) return null

        val cacheKey = computeCacheKey(source, profile)
        val outputDir = File(context.cacheDir, "visual_text_pdf/$cacheKey")
        val ineligibleMarker = File(outputDir, "ineligible.marker")
        readIneligibleCharCount(ineligibleMarker)?.let { knownChars ->
            if (knownChars < minSourceChars) return null
        }

        val metaFile = File(outputDir, "meta.json")
        val pagesFile = File(outputDir, "pages.dat")
        val offsetsFile = File(outputDir, "page_offsets.bin")
        if (metaFile.isFile && pagesFile.isFile && offsetsFile.isFile) {
            val cached = loadCachedResult(cacheKey, outputDir, metaFile, offsetsFile, profile)
            if (cached != null) {
                if (cached.charCount < minSourceChars) return null
                runCatching { outputDir.setLastModified(System.currentTimeMillis()) }
                return cached
            }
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

        if (totalChars < minSourceChars) {
            runCatching { ineligibleMarker.writeText(totalChars.toString()) }
            return null
        }

        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = profile.bodyFontSize
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val headingPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = profile.headingFontSize
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = profile.headerFontSize
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val headerRulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.DKGRAY
            strokeWidth = if (profile.format == VisualBookOutputFormat.VECTOR_PDF) 0.7f else 1.1f
        }
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            // Keep divider dark enough (<165 luminance) in 1-bit monochrome modes so column borders stay visible
            color = if (profile.format == VisualBookOutputFormat.VECTOR_PDF) 0xFFB8B8B8.toInt() else 0xFF787878.toInt()
            strokeWidth = if (profile.format == VisualBookOutputFormat.VECTOR_PDF) 0.6f else 1.0f
        }

        val cols = profile.columns.coerceAtLeast(1)
        val columnWidth = (profile.pageWidth - 2 * profile.marginX - (cols - 1) * profile.columnGap) / cols
        val columnWidthInt = columnWidth.toInt().coerceAtLeast(100)
        val rowsPerColumn = ((profile.bodyBottomY - profile.bodyTopY) / profile.lineHeight).toInt().coerceAtLeast(10)
        val maxLinesPerPage = rowsPerColumn * cols
        val bodyBaselineOffset = -bodyPaint.fontMetrics.ascent
        val headingBaselineOffset = -headingPaint.fontMetrics.ascent
        val maxHeaderWidth = profile.pageWidth - 2 * profile.marginX

        // Canonical display-name-independent artifact names inside content-MD5 cache directory
        val safeBaseName = "book"

        val generatedFiles = mutableListOf<File>()
        val tocEntries = mutableListOf<TocEntry>()
        var lastRecordedTocTitle: String? = null
        var pageCount = 0

        // Vector PDF state
        var vectorPdf: PdfDocument? = null
        var vectorPdfFile: File? = null
        var pagesInCurrentVolume = 0

        // Streaming 1-bit Bitmap PDF state
        var bitmapPdfWriter: StreamingBitmapPdfWriter? = null
        var bitmapPdfFile: File? = null

        // Shared single reusable bitmap & row buffers for 1-bit PNG / 1-bit Bitmap PDF modes (prevents OOM)
        val needBitmap = profile.format != VisualBookOutputFormat.VECTOR_PDF
        val reusableBitmap: Bitmap? = if (needBitmap) {
            Bitmap.createBitmap(profile.pageWidth, profile.pageHeight, Bitmap.Config.ARGB_8888)
        } else {
            null
        }
        val bitmapCanvas: Canvas? = reusableBitmap?.let(::Canvas)
        val rowArgbBuffer = if (needBitmap) IntArray(profile.pageWidth) else IntArray(0)
        val rowStride = (profile.pageWidth + 7) ushr 3
        val packedPageBits = if (needBitmap) ByteArray(rowStride * profile.pageHeight) else ByteArray(0)

        var pageLines = mutableListOf<Line>()
        var currentChapter = "开头"
        var pageFallbackChapter = currentChapter
        var currentByteOffset = 0L

        fun finishVectorPdf() {
            val doc = vectorPdf ?: return
            val file = vectorPdfFile ?: return
            FileOutputStream(file).use(doc::writeTo)
            doc.close()
            generatedFiles += file
            vectorPdf = null
            vectorPdfFile = null
            pagesInCurrentVolume = 0
        }

        fun beginVectorPdf() {
            val index = generatedFiles.size + 1
            vectorPdfFile = File(outputDir, "%s-part%02d.pdf".format(java.util.Locale.US, safeBaseName, index))
            vectorPdf = PdfDocument()
            pagesInCurrentVolume = 0
        }

        fun finishBitmapPdf() {
            val writer = bitmapPdfWriter ?: return
            val file = bitmapPdfFile ?: return
            writer.close()
            generatedFiles += file
            bitmapPdfWriter = null
            bitmapPdfFile = null
            pagesInCurrentVolume = 0
        }

        fun beginBitmapPdf() {
            val index = generatedFiles.size + 1
            val file = File(outputDir, "%s-part%02d.pdf".format(java.util.Locale.US, safeBaseName, index))
            bitmapPdfFile = file
            bitmapPdfWriter = StreamingBitmapPdfWriter(file, dpiScale = profile.pdfDpiScale)
            pagesInCurrentVolume = 0
        }

        fun drawPageOntoCanvas(canvas: Canvas, pageNumber: Int, lines: List<Line>): String {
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

            canvas.drawText(prefix + clippedChap + suffix, profile.marginX, profile.headerBaselineY, headerPaint)
            canvas.drawLine(
                profile.marginX,
                profile.headerRuleY,
                profile.pageWidth - profile.marginX,
                profile.headerRuleY,
                headerRulePaint,
            )
            for (c in 1 until cols) {
                val dividerX = profile.marginX + c * columnWidth + (c - 1) * profile.columnGap + profile.columnGap / 2f
                canvas.drawLine(dividerX, profile.bodyTopY, dividerX, profile.bodyBottomY, dividerPaint)
            }

            lines.forEachIndexed { index, line ->
                if (line.text.isNotEmpty()) {
                    val column = index / rowsPerColumn
                    val row = index % rowsPerColumn
                    val x = profile.marginX + column * (columnWidth + profile.columnGap)
                    val rowTop = profile.bodyTopY + row * profile.lineHeight
                    val paint = if (line.isHeading) headingPaint else bodyPaint
                    val baseline = rowTop + if (line.isHeading) headingBaselineOffset else bodyBaselineOffset
                    canvas.drawText(line.text, x, baseline, paint)
                }
            }
            return lastChap
        }

        fun packCurrentBitmapTo1Bit() {
            val bmp = reusableBitmap ?: return
            for (y in 0 until profile.pageHeight) {
                bmp.getPixels(rowArgbBuffer, 0, profile.pageWidth, 0, y, profile.pageWidth, 1)
                MonochromeBookEncoder.packArgbRowTo1Bit(
                    argbRow = rowArgbBuffer,
                    width = profile.pageWidth,
                    dest = packedPageBits,
                    destOffset = y * rowStride,
                )
            }
        }

        try {
            BufferedOutputStream(FileOutputStream(pagesFile)).use { pagesOut ->
                DataOutputStream(BufferedOutputStream(FileOutputStream(offsetsFile))).use { offsetsOut ->

                    fun writePage(lines: List<Line>) {
                        val pageNumber = pageCount + 1
                        if (pageNumber == 1 || pageNumber % 25 == 0) {
                            onProgress?.invoke("正在排版视觉书页：$displayName（第 $pageNumber 页）...")
                        }

                        val lastChap: String = when (profile.format) {
                            VisualBookOutputFormat.VECTOR_PDF -> {
                                if (vectorPdf == null || pagesInCurrentVolume >= profile.maxPagesPerFile) {
                                    finishVectorPdf()
                                    beginVectorPdf()
                                }
                                val document = vectorPdf ?: return
                                val pageInfo = PdfDocument.PageInfo.Builder(
                                    profile.pageWidth,
                                    profile.pageHeight,
                                    pageNumber,
                                ).create()
                                val page = document.startPage(pageInfo)
                                val lc = drawPageOntoCanvas(page.canvas, pageNumber, lines)
                                document.finishPage(page)
                                pagesInCurrentVolume++
                                lc
                            }

                            VisualBookOutputFormat.BITMAP_PDF -> {
                                if (bitmapPdfWriter == null || pagesInCurrentVolume >= profile.maxPagesPerFile) {
                                    finishBitmapPdf()
                                    beginBitmapPdf()
                                }
                                val canvas = bitmapCanvas ?: return
                                canvas.drawColor(Color.WHITE)
                                val lc = drawPageOntoCanvas(canvas, pageNumber, lines)
                                packCurrentBitmapTo1Bit()
                                bitmapPdfWriter?.addPage(profile.pageWidth, profile.pageHeight, packedPageBits)
                                pagesInCurrentVolume++
                                lc
                            }

                            VisualBookOutputFormat.PNG_IMAGES -> {
                                val canvas = bitmapCanvas ?: return
                                canvas.drawColor(Color.WHITE)
                                val lc = drawPageOntoCanvas(canvas, pageNumber, lines)
                                packCurrentBitmapTo1Bit()
                                val pngFile = File(outputDir, "%s-p%04d.png".format(java.util.Locale.US, safeBaseName, pageNumber))
                                MonochromeBookEncoder.write1BitPngFile(
                                    outputFile = pngFile,
                                    width = profile.pageWidth,
                                    height = profile.pageHeight,
                                    packedPageBits,
                                )
                                generatedFiles += pngFile
                                lc
                            }
                        }

                        val pagePlainBytes = lines.joinToString("\n") { it.text }.toByteArray(Charsets.UTF_8)
                        pagesOut.write(pagePlainBytes)
                        offsetsOut.writeLong(currentByteOffset)
                        offsetsOut.writeInt(pagePlainBytes.size)
                        currentByteOffset += pagePlainBytes.size

                        pageCount++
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
                    finishVectorPdf()
                    finishBitmapPdf()
                }
            }

            if (generatedFiles.isEmpty() || pageCount == 0) {
                outputDir.deleteRecursively()
                return null
            }

            val tocSummary = buildCompactTocSummary(tocEntries, pageCount)
            val metaJson = JSONObject()
                .put("pageCount", pageCount)
                .put("volumeCount", generatedFiles.size)
                .put("charCount", totalChars)
                .put("format", profile.format.name)
                .put("profileSignature", profile.cacheSignature())
                .put("tocSummary", tocSummary)
            metaFile.writeText(metaJson.toString())

            return Result(
                bookId = cacheKey,
                outputFiles = generatedFiles,
                format = profile.format,
                pageCount = pageCount,
                charCount = totalChars,
                tocSummary = tocSummary,
            )
        } catch (error: Throwable) {
            runCatching { vectorPdf?.close() }
            runCatching { bitmapPdfWriter?.close() }
            outputDir.deleteRecursively()
            if (error is CancellationException) throw error
            throw error
        } finally {
            reusableBitmap?.recycle()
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

    internal fun computeSourceMd5(source: File): String {
        val statKey = "${source.absolutePath}|${source.lastModified()}|${source.length()}"
        synchronized(sourceMd5Memo) {
            sourceMd5Memo[statKey]?.let { return it }
        }
        val digest = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(64 * 1024)
        source.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        val md5Hex = digest.digest().joinToString("") { "%02x".format(java.util.Locale.US, it) }
        if (source.isFile) {
            synchronized(sourceMd5Memo) {
                sourceMd5Memo[statKey] = md5Hex
            }
        }
        return md5Hex
    }

    internal fun computeCacheKey(
        source: File,
        profile: VisualBookLayoutProfile = VisualBookProfiles.GOOGLE_VECTOR_PDF,
    ): String = computeCacheKeyFromMd5(computeSourceMd5(source), profile)

    internal fun computeCacheKeyFromMd5(
        contentMd5: String,
        profile: VisualBookLayoutProfile = VisualBookProfiles.GOOGLE_VECTOR_PDF,
    ): String = sha256("md5:$contentMd5|spec:${profile.cacheSignature()}".toByteArray(Charsets.UTF_8))

    private fun readIneligibleCharCount(marker: File): Int? =
        if (!marker.isFile) null
        else runCatching { marker.readText().trim().toIntOrNull() }.getOrNull()

    private fun loadCachedResult(
        cacheKey: String,
        outputDir: File,
        metaFile: File,
        offsetsFile: File,
        profile: VisualBookLayoutProfile,
    ): Result? = runCatching {
        val expectedFormat = profile.format
        val ext = if (expectedFormat == VisualBookOutputFormat.PNG_IMAGES) ".png" else ".pdf"
        val files = outputDir.listFiles()
            ?.filter { it.name.endsWith(ext) && it.isFile && it.length() > 0L }
            ?.sortedBy { it.name }
            .orEmpty()
        if (files.isEmpty()) return null
        val meta = JSONObject(metaFile.readText())
        val cachedFormat = meta.optString("format", "")
        if (cachedFormat.isNotEmpty() && cachedFormat != expectedFormat.name) return null
        val pageCount = meta.optInt("pageCount", -1)
        val charCount = meta.optInt("charCount", 0)
        val tocSummary = meta.optString("tocSummary", "")
        if (pageCount <= 0 || offsetsFile.length() != pageCount.toLong() * 12L) return null
        val expectedFileCount = if (expectedFormat == VisualBookOutputFormat.PNG_IMAGES) {
            pageCount
        } else {
            val maxPerVol = profile.maxPagesPerFile.coerceAtLeast(1)
            (pageCount + maxPerVol - 1) / maxPerVol
        }
        if (files.size != expectedFileCount) return null
        Result(
            bookId = cacheKey,
            outputFiles = files,
            format = expectedFormat,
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
