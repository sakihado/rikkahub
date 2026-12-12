package me.rerere.rikkahub.data.ai.transformers

import android.net.Uri
import android.util.Log
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.GoogleVisualTextPdfMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import me.rerere.rikkahub.data.datastore.findProvider
import java.io.File

private const val TAG = "DocumentAsPromptTransformer"

object DocumentAsPromptTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val provider = ctx.model.findProvider(ctx.settings.providers)
        // 只有在「原生上传」或「inline 上传」任一开启时，PDF 才跳过本地纯文本提取，交给 GoogleProvider 原样发送
        val useGeminiFileParts = provider is ProviderSetting.Google && !provider.vertexAI &&
            (provider.useNativeFileUpload || provider.useInlineFileUpload)
        val useVisualTextPdf = shouldUseVisualTextPdf(provider, ctx.model)

        return withContext(Dispatchers.IO) {
            messages.map { message ->
                val prefixPrompts = mutableListOf<UIMessagePart.Text>()
                val transformedParts = mutableListOf<UIMessagePart>()
                message.parts.forEach { part ->
                    if (part !is UIMessagePart.Document) {
                        transformedParts += part
                        return@forEach
                    }

                    if (useVisualTextPdf && part.isLongTextCandidate()) {
                        val source = VisualTextPdfConverter.sourceFile(part.url)
                        if (source != null && source.isFile && source.length() > VisualTextPdfConverter.MAX_SOURCE_BYTES) {
                            throw IllegalStateException(
                                "长文本附件超过视觉 PDF 转换上限（32 MB）：${part.fileName}"
                            )
                        }
                        if (source != null && source.isFile) {
                            val converted = try {
                                VisualTextPdfConverter.convert(ctx.context, source, part.fileName)
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                Log.e(TAG, "Failed to convert ${part.fileName} to visual PDF", error)
                                throw IllegalStateException(
                                    "长文本转视觉 PDF 失败：${part.fileName}（${error.message ?: "未知错误"}）",
                                    error,
                                )
                            }
                            if (converted != null) {
                                prefixPrompts += UIMessagePart.Text(
                                    "Long text attachment \"${part.fileName}\" is provided as a paginated PDF. " +
                                        "Book ID: ${converted.bookId}. Each page header contains a global page number " +
                                        "(P.0001, ...) and its chapter heading. For exact details, read only a specific " +
                                        "page with book_read_page(book_id, page); do not search the book in a loop."
                                )
                                val metadata = GoogleVisualTextPdfMetadata(
                                    pageImageOnly = true,
                                    mediaResolution = "MEDIA_RESOLUTION_MEDIUM",
                                ).toMetadata()
                                converted.pdfFiles.forEach { pdf ->
                                    transformedParts += UIMessagePart.Document(
                                        url = Uri.fromFile(pdf).toString(),
                                        fileName = pdf.name,
                                        mime = "application/pdf",
                                        metadata = metadata,
                                    )
                                }
                                return@forEach
                            }
                        }
                    }

                    // 对于支持 Gemini Files API 的 PDF，跳过本地文本提取，保留版式交由 GoogleProvider 上传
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
        }
    }

    private fun UIMessagePart.Document.isLongTextCandidate(): Boolean =
        fileName.endsWith(".txt", ignoreCase = true) ||
            fileName.endsWith(".epub", ignoreCase = true) ||
            mime.equals("text/plain", ignoreCase = true) ||
            mime.equals("application/epub+zip", ignoreCase = true)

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
