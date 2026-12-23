package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import me.rerere.ai.ui.GoogleVisualTextPdfMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.VisualBookImageMetadata
import me.rerere.ai.ui.toMetadata
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import java.io.File

internal fun buildVisualBookParts(
    originalFileName: String,
    converted: VisualTextPdfConverter.Result,
    spec: VisualBookSpec,
): List<UIMessagePart> = buildList {
    val unitLabel = when {
        converted.format == VisualBookOutputFormat.PNG_IMAGES -> "visual page images"
        converted.outputFiles.size > 1 -> "PDF pages split across ${converted.outputFiles.size} sequential PDF volumes"
        else -> "PDF pages"
    }
    val intro = buildString {
        append("Long book attachment \"$originalFileName\" ")
        append("(${converted.charCount} chars, ${converted.pageCount} $unitLabel) ")
        append("is loaded in full as multi-column visual book pages. ")
        append("Book ID: ${converted.bookId}. ")
        append("Each page top header shows `【P.xxxx | Chapter】`. ")
        append("Discuss plot, characters, writing style, and foreshadowing directly from these full-book pages; ")
        append("call `book_read_page(book_id, page, end_page)` only when verifying exact wording or ambiguous small print ")
        append("(reads 1-${VisualTextPdfConverter.MAX_PAGES_PER_TOOL_CALL} consecutive pages per call; never loop across the book).")
        if (converted.tocSummary.isNotBlank()) {
            append("\n\n")
            append(converted.tocSummary)
        }
    }
    add(UIMessagePart.Text(intro))

    if (converted.format == VisualBookOutputFormat.PNG_IMAGES) {
        val imgMeta = VisualBookImageMetadata(
            visualBookPage = true,
            openAiDetail = spec.openAiDetail,
            googleMediaResolution = spec.googleResolution?.generateContentLevel,
        ).toMetadata()
        converted.outputFiles.forEach { png ->
            add(
                UIMessagePart.Image(
                    url = png.toPath().toUri().toASCIIString(),
                    metadata = imgMeta,
                )
            )
        }
    } else {
        val pdfMeta = GoogleVisualTextPdfMetadata(
            pageImageOnly = spec.useGemini4PageImageLayer,
            visualBookPdf = true,
            mediaResolution = spec.googleResolution?.generateContentLevel,
        ).toMetadata()
        val friendlyBase = originalFileName.substringBeforeLast('.', originalFileName)
            .ifBlank { "book" }
            .replace(Regex("[^\\p{L}\\p{N}._-]"), "_")
            .take(64)
        val totalVolumes = converted.outputFiles.size
        converted.outputFiles.forEachIndexed { index, pdf ->
            val partName = if (totalVolumes <= 1) {
                "$friendlyBase.pdf"
            } else {
                "%s-part%02dof%02d.pdf".format(java.util.Locale.US, friendlyBase, index + 1, totalVolumes)
            }
            add(
                UIMessagePart.Document(
                    url = pdf.toPath().toUri().toASCIIString(),
                    fileName = partName,
                    mime = "application/pdf",
                    metadata = pdfMeta,
                )
            )
        }
    }
}

internal fun readDocumentContent(document: UIMessagePart.Document, file: File): String = when {
    document.mime.equals("application/pdf", ignoreCase = true) -> PdfParser.parserPdf(file)
    document.mime.equals("application/vnd.openxmlformats-officedocument.wordprocessingml.document", true) ->
        DocxParser.parse(file)
    document.mime.equals("application/vnd.openxmlformats-officedocument.presentationml.presentation", true) ->
        PptxParser.parse(file)
    document.mime.equals("application/epub+zip", true) || document.fileName.endsWith(".epub", true) ->
        EpubParser.parse(file)
    else -> file.readText()
}

internal fun Context.renderBook(
    document: UIMessagePart.Document,
    source: File,
    spec: VisualBookSpec,
    progress: (String) -> Unit,
): List<UIMessagePart>? {
    check(source.length() <= VisualTextPdfConverter.MAX_SOURCE_BYTES) {
        "长文本附件超过视觉书页转换上限（32 MB）：${document.fileName}"
    }
    // convert already checks the format threshold, cached metadata and ineligible markers.
    val result = VisualTextPdfConverter.convert(
        context = this, source = source, displayName = document.fileName, mime = document.mime,
        profile = spec.profile, minSourceChars = spec.minSourceChars, onProgress = progress,
    ) ?: return null
    return buildVisualBookParts(document.fileName, result, spec)
}
