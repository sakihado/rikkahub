package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.ai.context.ProjectedText
import me.rerere.rikkahub.data.ai.context.from
import java.io.File
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.requestNote
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isVisualBookImagePart
import me.rerere.ai.ui.isVisualBookPdfPart
import me.rerere.ai.ui.projectParts
import me.rerere.ai.util.isOmitted
import me.rerere.rikkahub.data.ai.transformers.VisualBookSpec
import me.rerere.rikkahub.data.ai.transformers.isVisualBookCandidateFormat
import me.rerere.rikkahub.data.ai.transformers.readDocumentContent
import me.rerere.rikkahub.data.ai.transformers.renderSpec

internal class UnmeasuredAttachment : IllegalStateException("Candidate requires a new attachment conversion")

internal data class AttachmentView(val book: UIMessage?, val history: List<UIMessage>)

/** Single-writer, turn-local memo. Only completed text and visual file references, never bitmap/encoded bytes. */
internal class TurnAttachments(
    private val capabilities: ProviderCapabilities,
    private val render: (UIMessagePart.Document, File, VisualBookSpec, (String) -> Unit) -> List<UIMessagePart>?,
    private val ocr: suspend (UIMessagePart.Image) -> String,
    private val mediaRevision: (String) -> String? = AppRequestMeter.files::mediaRevision,
    private val read: (UIMessagePart.Document, File) -> String = ::readDocumentContent,
) {
    private data class Key(
        val uri: String, val revision: String?, val name: String, val mime: String,
        val pdf: ProviderCapabilities.Pdf, val book: ProviderCapabilities.Book?,
    )

    private class Result(val text: String = "", val pages: List<UIMessagePart>? = null, val reusable: Boolean = true) {
        val weight = text.length + pages.orEmpty().sumOf { if (it is UIMessagePart.Text) it.text.length else 512 }
    }

    private val spec = capabilities.book?.renderSpec()
    private val cache = LinkedHashMap<Key, Result>(16, 0.75f, true)
    private var weight = 0

    private suspend fun derive(key: Key, file: File, load: suspend () -> Result): Result {
        currentCoroutineContext().ensureActive()
        cache[key]?.let { return it }
        val result = load()
        currentCoroutineContext().ensureActive()
        if (!result.reusable || result.weight > MAX_CHARS || !file.isFile ||
            key.revision == null || mediaRevision(key.uri) != key.revision) return result
        while (cache.size >= MAX_ENTRIES || weight + result.weight > MAX_CHARS) {
            weight -= cache.remove(cache.keys.first())!!.weight
        }
        cache[key] = result
        weight += result.weight
        return result
    }

    /** One initial projection and its alternatives. Even a failed or evicted OCR must not
     * cause a second bill merely to compare candidates. Failures are not cached across steps. */
    inner class Preparation {
        private val recognized = mutableMapOf<Key, UIMessagePart.Text>()
        private var initial = true

        suspend fun project(messages: List<UIMessage>, progress: (String) -> Unit): AttachmentView {
            val view = this@TurnAttachments.project(messages, progress) image@{ image ->
                val file = localFile(image.url) ?: return@image UIMessagePart.Text("[Image]")
                val key = file.key(image.url, "", "ocr")
                recognized[key] ?: run {
                    if (!initial) throw UnmeasuredAttachment()
                    recognize(image, key, file, progress).also { recognized[key] = it }
                }
            }
            initial = false
            return view
        }
    }

    suspend fun project(messages: List<UIMessage>, progress: (String) -> Unit = {}): AttachmentView =
        Preparation().project(messages, progress)

    private suspend fun project(
        messages: List<UIMessage>,
        progress: (String) -> Unit,
        projectImage: suspend (UIMessagePart.Image) -> UIMessagePart.Text,
    ): AttachmentView {
        if (messages.none { m -> m.parts.any { it is UIMessagePart.Document || it is UIMessagePart.Image } }) {
            return AttachmentView(null, messages)
        }
        return withContext(Dispatchers.IO) {
            val pinned = linkedMapOf<Key, List<UIMessagePart>>()
            var origin: UIMessage? = null
            val history = messages.mapNotNull { message ->
                if (message.parts.none { it is UIMessagePart.Document || it is UIMessagePart.Image }) return@mapNotNull message
                val prefix = mutableListOf<UIMessagePart>()
                val body = mutableListOf<UIMessagePart>()
                val origins = mutableListOf<Int?>()
                for ((index, part) in message.parts.withIndex()) {
                    when {
                        part is UIMessagePart.Image && !capabilities.acceptsImages && !part.isOmitted() &&
                            !part.isVisualBookImagePart() && part.url.startsWith("file:") -> {
                            origins.add(null)
                            body += projectImage(part).from(ProjectedText.ATTACHMENT)
                        }
                        part is UIMessagePart.Document && !part.isOmitted() && !part.isVisualBookPdfPart() -> {
                            val file = localFile(part.url)
                            val path = file?.takeIf { it.parentFile?.name == "upload" }?.let { " path=\"/upload/${it.name}\"" }.orEmpty()
                            val tag = "<UploadFile name=\"${part.fileName}\"$path"
                            if (capabilities.pdf.accepts(part) && !part.url.startsWith("data:") && file?.isFile != true) {
                                origins.add(null)
                                body += UIMessagePart.Text("[Attachment unavailable: ${part.fileName}; restore or reattach the original]")
                                    .from(ProjectedText.ATTACHMENT)
                                continue
                            }
                            if (capabilities.pdf.accepts(part)) {
                                if (path.isNotEmpty()) prefix += UIMessagePart.Text("$tag note=\"Attached natively via Gemini File API\" />").from(ProjectedText.ATTACHMENT)
                                origins.add(index)
                                body += part
                                continue
                            }
                            val key = file?.takeIf { it.isFile }?.key(part.url, part.fileName, part.mime)
                            if (key != null && key in pinned) continue
                            val result = if (key == null) Result("[ERROR, file not found: ${part.fileName}]")
                                else derive(key, file) { document(part, file, progress) }
                            if (result.pages != null) {
                                if (origin == null) origin = message
                                pinned[checkNotNull(key)] = result.pages
                            } else {
                                prefix += UIMessagePart.Text("$tag>\n```\n${result.text}\n```\n</UploadFile>").from(ProjectedText.ATTACHMENT)
                                origins.add(index)
                                body += part
                            }
                        }
                        else -> {
                            origins.add(index)
                            body += part
                        }
                    }
                }
                when {
                    prefix.isEmpty() && body == message.parts -> message
                    body.isEmpty() && prefix.isEmpty() -> null
                    else -> message.projectParts(prefix + body) { origins.getOrNull(it - prefix.size) }
                }
            }
            AttachmentView(origin?.requestNote("book", "")?.copy(parts = pinned.values.flatten()), history)
        }
    }

    private fun document(part: UIMessagePart.Document, file: File, progress: (String) -> Unit): Result {
        if (spec != null && part.isVisualBookCandidateFormat()) {
            render(part, file, spec, progress)?.let { return Result(pages = it) }
        }
        return try {
            Result(read(part, file))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result("[ERROR, failed to read file: ${part.fileName}]", reusable = false)
        }
    }

    private suspend fun recognize(
        image: UIMessagePart.Image, key: Key, file: File, progress: (String) -> Unit,
    ): UIMessagePart.Text {
        return try {
            val value = derive(key, file) {
                progress("正在识别图片...")
                Result(ocr(image))
            }
            UIMessagePart.Text(value.text)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            UIMessagePart.Text("[ERROR, OCR failed]")
        }
    }

    private fun File.key(uri: String, name: String, mime: String) =
        Key(uri, mediaRevision(uri), name, mime, capabilities.pdf, capabilities.book)

    private fun localFile(uri: String) = runCatching { File(URI(uri)) }.getOrNull()

    private companion object {
        const val MAX_ENTRIES = 64
        const val MAX_CHARS = 8 * 1024 * 1024
    }
}
