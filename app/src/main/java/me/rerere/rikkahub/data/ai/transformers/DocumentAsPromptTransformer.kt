package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.GoogleVisualTextPdfResolution
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.GoogleVisualTextPdfMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.VisualBookImageMetadata
import me.rerere.ai.ui.isVisualBookPdfPart
import me.rerere.ai.ui.toMetadata
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import java.io.File

private const val TAG = "DocumentAsPromptTransformer"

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
                    url = Uri.fromFile(png).toString(),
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
                    url = Uri.fromFile(pdf).toString(),
                    fileName = partName,
                    mime = "application/pdf",
                    metadata = pdfMeta,
                )
            )
        }
    }
}

internal object DocumentAsPromptTransformer {
    suspend fun transform(
        messages: List<UIMessage>,
        context: Context,
        model: Model,
        provider: ProviderSetting,
        processingStatus: MutableStateFlow<String?>,
    ): List<UIMessage> {
        // 只有在「原生上传」或「inline 上传」任一开启时，PDF 才跳过本地纯文本提取，交给 GoogleProvider 原样发送
        val useGeminiFileParts = provider is ProviderSetting.Google && !provider.vertexAI &&
            (provider.useNativeFileUpload || provider.useInlineFileUpload)
        val visualSpec = resolveVisualBookSpec(provider, model)

        return withContext(Dispatchers.IO) {
            try {
                messages.map { message ->
                    val prefixPrompts = mutableListOf<UIMessagePart.Text>()
                    val transformedParts = mutableListOf<UIMessagePart>()
                    message.parts.forEach { part ->
                        if (part !is UIMessagePart.Document) {
                            transformedParts += part
                            return@forEach
                        }

                        // 已由前置置顶步骤转换为视觉书页 PDF 的部件直接放行，避免二次解析提取文本
                        if (part.isVisualBookPdfPart()) {
                            transformedParts += part
                            return@forEach
                        }

                        if (visualSpec != null && part.isVisualBookCandidateFormat()) {
                            val source = VisualTextPdfConverter.sourceFile(part.url)
                            if (source != null && source.isFile && source.length() > VisualTextPdfConverter.MAX_SOURCE_BYTES) {
                                throw IllegalStateException(
                                    "长文本附件超过视觉书页转换上限（32 MB）：${part.fileName}"
                                )
                            }
                            if (source != null && source.isFile) {
                                val converted = try {
                                    VisualTextPdfConverter.convert(
                                        context = context,
                                        source = source,
                                        displayName = part.fileName,
                                        mime = part.mime,
                                        profile = visualSpec.profile,
                                        minSourceChars = visualSpec.minSourceChars,
                                        onProgress = { processingStatus.value = it },
                                    )
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Exception) {
                                    Log.e(TAG, "Failed to convert ${part.fileName} to visual book", error)
                                    throw IllegalStateException(
                                        "长文本转视觉书页失败：${part.fileName}（${error.message ?: "未知错误"}）",
                                        error,
                                    )
                                }
                                if (converted != null) {
                                    buildVisualBookParts(part.fileName, converted, visualSpec).forEach { built ->
                                        if (built is UIMessagePart.Text) {
                                            prefixPrompts += built
                                        } else {
                                            transformedParts += built
                                        }
                                    }
                                    return@forEach
                                }
                            }
                        }

                        // 对于支持 Gemini Files API / Inline 的原生 PDF，跳过本地文本提取，保留版式交由 GoogleProvider 发送
                        val isPdf = part.mime.equals("application/pdf", ignoreCase = true) ||
                            part.fileName.endsWith(".pdf", ignoreCase = true)
                        if (useGeminiFileParts && isPdf) {
                            val path = resolveWorkspacePath(part)
                            if (path != null) {
                                prefixPrompts += UIMessagePart.Text(
                                    "<UploadFile name=\"${part.fileName}\" path=\"$path\" note=\"Attached natively via Gemini File API\" />"
                                )
                            }
                            transformedParts += part
                            return@forEach
                        }

                        val content = readDocumentContent(part)
                        val path = resolveWorkspacePath(part)
                        val pathAttr = path?.let { " path=\"$it\"" } ?: ""
                        val prompt = """
                            <UploadFile name="${part.fileName}"$pathAttr>
                            ```
                            $content
                            ```
                            </UploadFile>
                        """.trimIndent()
                        prefixPrompts += UIMessagePart.Text(prompt)
                        transformedParts += part
                    }
                    message.copy(parts = prefixPrompts + transformedParts)
                }
            } finally {
                processingStatus.value = null
            }
        }
    }

    private fun parsePdfAsText(file: File): String = PdfParser.parserPdf(file)

    private fun parseDocxAsText(file: File): String = DocxParser.parse(file)

    private fun parsePptxAsText(file: File): String = PptxParser.parse(file)

    private fun parseEpubAsText(file: File): String = EpubParser.parse(file)

    // 上传文件保存在 filesDir/upload 下, 该目录通过 proot 挂载到 workspace 的 /upload
    // 返回文件在 workspace 内的绝对路径, 便于 AI 用 workspace 工具直接读取原始文件
    private fun resolveWorkspacePath(document: UIMessagePart.Document): String? {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull() ?: return null
        if (file.parentFile?.name != "upload") return null
        return "/upload/${file.name}"
    }

    private fun readDocumentContent(document: UIMessagePart.Document): String {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull()
            ?: return "[ERROR, invalid file uri: ${document.fileName}]"
        if (!file.exists() || !file.isFile) {
            return "[ERROR, file not found: ${document.fileName}]"
        }
        return runCatching {
            when {
                document.mime.equals("application/pdf", ignoreCase = true) -> parsePdfAsText(file)
                document.mime.equals(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    ignoreCase = true,
                ) -> parseDocxAsText(file)
                document.mime.equals(
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                    ignoreCase = true,
                ) -> parsePptxAsText(file)
                document.mime.equals("application/epub+zip", ignoreCase = true) ||
                    document.fileName.endsWith(".epub", ignoreCase = true) -> parseEpubAsText(file)
                else -> file.readText()
            }
        }.getOrElse {
            "[ERROR, failed to read file: ${document.fileName}]"
        }
    }
}
