package me.rerere.ai.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderProtocol
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.requestProtocol
import me.rerere.ai.ui.AttachmentBudgetMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isVisualBookImagePart
import me.rerere.ai.ui.isVisualBookPdfPart
import me.rerere.ai.ui.metadataAs
import kotlin.uuid.Uuid

/** The same headroom applies to the projected request and a late change of transport. */
val Model.requestBodyLimitBytes: Long
    get() = if (requestSizeLimitMb > 0) requestSizeLimitMb * 1024L * 1024 * 95 / 100 else Long.MAX_VALUE

/** Only local file facts are external. The engine owns routing, omission and base64 accounting. */
interface RequestFiles {
    fun length(url: String): Long
    fun imageBase64Bytes(url: String, exact: Boolean, passthroughLossless: Boolean): Long?
    /** Content/stat revision of a local file URI, used to invalidate turn caches and input prefix anchors. */
    fun mediaRevision(url: String): String? = null

    /** Only true confirms an existing regular local file. A size or revision is not proof. */
    fun isRegularFile(url: String): Boolean? = null

    companion object {
        val NONE: RequestFiles = object : RequestFiles {
            override fun length(url: String): Long = 0L
            override fun imageBase64Bytes(url: String, exact: Boolean, passthroughLossless: Boolean): Long? = null
        }
    }
}

/**
 * 一次请求体的体积估算。
 *
 * 只做估算，不生成真实 JSON：文本按 UTF-8 字节、图片按压缩后的 Base64 长度、
 * 走 Gemini File API 的附件按 URI 的固定开销计。
 */
data class RequestSizeEstimate(
    val bytes: Long,
    val attachmentCount: Int,
    val omittedCount: Int,
    // 是否包含未编码图片的经验估算（界面展示时加 "≈" 前缀）
    val approximate: Boolean,
)

/** 单个附件的体积信息，供「压缩附件」预览使用 */
data class AttachmentSize(
    val messageId: Uuid,
    val messageIndex: Int,
    val partIndex: Int,
    val label: String,
    val bytes: Long,
    val omitted: Boolean,
    val savedBytes: Long? = null,
)

// File API 只传一个 URI，加上 mimeType 之类的字段大约这么多
private const val FILE_DATA_PART_BYTES = 256L

/**
 * 估算这些消息作为一次请求发出时的 body 体积。
 *
 * @param target 当前请求的回放目标；用于判断附件是否会走 Gemini File API（走 fileData 时几乎不占体积）
 * @param exact true 时会对图片做一次真实编码（结果进缓存，发送时直接复用），否则用经验值估算
 */
suspend fun List<UIMessage>.estimateRequestBytes(
    target: ReplayTarget,
    files: RequestFiles,
    exact: Boolean = false,
): RequestSizeEstimate {
    val view = map { it.renderHistoryTrim({ SIZING_REF }) }
    return view.measurementPayload(target).size(files, exact)
}

internal suspend fun List<UIMessage>.countedBytes(
    target: ReplayTarget,
    files: RequestFiles,
    exact: Boolean,
): RequestSizeEstimate = withContext(Dispatchers.IO) {
    var bytes = 0L
    var attachments = 0
    var omitted = 0
    var approximate = false

    suspend fun walk(message: UIMessage, parts: List<UIMessagePart>) {
        for (part in parts) {
            when (part) {
                is UIMessagePart.Text -> bytes += part.text.toByteArray().size.toLong()
                is UIMessagePart.Reasoning -> bytes += part.reasoning.toByteArray().size.toLong()
                is UIMessagePart.Image,
                is UIMessagePart.Video,
                is UIMessagePart.Audio,
                is UIMessagePart.Document -> {
                    attachments++
                    if (part.isOmitted()) {
                        omitted++
                        bytes += placeholderBytes(part)
                        continue
                    }
                    val (size, isApproximate) = part.estimateBytes(target.provider, files, exact)
                    bytes += size
                    approximate = approximate || isApproximate
                }

                is UIMessagePart.Tool -> {
                    bytes += part.callCost().bytes
                    walk(message, part.output)
                }

                is UIMessagePart.ServerTool -> bytes += part.replayBytes()

                else -> Unit
            }
        }
    }

    forEach { message ->
        bytes += message.googlePartSignatureBytes(target)
        walk(message, message.parts)
    }

    RequestSizeEstimate(
        bytes = bytes,
        attachmentCount = attachments,
        omittedCount = omitted,
        approximate = approximate,
    )
}

/**
 * 列出这些消息里的附件（按出现顺序，即从旧到新），供「压缩附件」选择省略范围。
 */
suspend fun List<UIMessage>.listAttachments(
    provider: ProviderSetting?,
    files: RequestFiles,
    include: (Uuid, Int) -> Boolean = { _, _ -> true },
): List<AttachmentSize> =
    withContext(Dispatchers.IO) {
        val result = mutableListOf<AttachmentSize>()
        val messages = this@listAttachments
        for (messageIndex in messages.indices) {
            val message = messages[messageIndex]
            for (partIndex in message.parts.indices) {
                val part = message.parts[partIndex]
                if (!part.isAttachmentPart() || !include(message.id, partIndex)) continue
                if (provider.mediaProjection(message.role, part) == MediaProjection.UNSUPPORTED) continue
                result += AttachmentSize(
                    messageId = message.id,
                    messageIndex = messageIndex,
                    partIndex = partIndex,
                    label = part.attachmentLabel(),
                    bytes = part.estimateBytes(provider, files, exact = false).first,
                    omitted = part.isOmitted(),
                )
            }
        }
        result
    }

internal enum class MediaProjection { NATIVE, EXTRACTED, UNSUPPORTED }

/** Applies after OCR and visual-book conversion. A plain document remains beside its
 * extracted text for adapters but contributes no native media to a request. */
internal fun ProviderSetting?.mediaProjection(role: MessageRole, part: UIMessagePart): MediaProjection {
    val protocol = this?.requestProtocol()
    if (part is UIMessagePart.Document && !part.isVisualBookPdfPart() && !ProviderCapabilities.pdfMode(this).accepts(part)) {
        return MediaProjection.EXTRACTED
    }
    if (protocol == null) return MediaProjection.NATIVE
    val assistant = role == MessageRole.ASSISTANT
    val native = when {
        role == MessageRole.SYSTEM && protocol != ProviderProtocol.OPENAI_CHAT_COMPLETIONS -> false
        part is UIMessagePart.Image -> true
        protocol == ProviderProtocol.GOOGLE_GENERATE_CONTENT || protocol == ProviderProtocol.GOOGLE_INTERACTIONS ->
            (!assistant || protocol == ProviderProtocol.GOOGLE_GENERATE_CONTENT) &&
                (part !is UIMessagePart.Document || ProviderCapabilities.pdfMode(this).accepts(part))
        part is UIMessagePart.Document -> !assistant || protocol == ProviderProtocol.CLAUDE_MESSAGES
        part is UIMessagePart.Video -> !assistant && protocol == ProviderProtocol.OPENAI_CHAT_COMPLETIONS
        else -> false
    }
    return if (native) MediaProjection.NATIVE else MediaProjection.UNSUPPORTED
}

fun UIMessagePart.isAttachmentPart(): Boolean =
    this is UIMessagePart.Image ||
        this is UIMessagePart.Video ||
        this is UIMessagePart.Audio ||
        this is UIMessagePart.Document

fun UIMessagePart.isOmitted(): Boolean =
    metadataAs<AttachmentBudgetMetadata>()?.omitted == true

private fun String.mediaLabel(kind: String) = if (startsWith("data:")) kind else substringAfterLast('/').ifBlank { kind }

fun UIMessagePart.attachmentLabel(): String = when (this) {
    is UIMessagePart.Image -> url.mediaLabel("image")
    is UIMessagePart.Video -> url.mediaLabel("video")
    is UIMessagePart.Audio -> url.mediaLabel("audio")
    is UIMessagePart.Document -> fileName.ifBlank { "document" }
    else -> ""
}

private fun placeholderBytes(part: UIMessagePart): Long =
    part.attachmentLabel().toByteArray().size.toLong() + 64

/** 该附件是否会以 Gemini File API 的 fileData 形式发送（body 里只有一个 URI） */
private fun usesFileData(provider: ProviderSetting?, part: UIMessagePart): Boolean {
    if (provider !is ProviderSetting.Google || provider.vertexAI) return false
    if (!provider.useNativeFileUpload) return false
    return when (part) {
        is UIMessagePart.Video, is UIMessagePart.Audio -> true
        is UIMessagePart.Document -> part.mime.equals("application/pdf", true) ||
            part.fileName.endsWith(".pdf", true)
        // 图片目前始终走 inlineData
        else -> false
    }
}

private fun UIMessagePart.estimateBytes(
    provider: ProviderSetting?,
    files: RequestFiles,
    exact: Boolean,
): Pair<Long, Boolean> {
    val url = when (this) {
        is UIMessagePart.Audio -> url
        is UIMessagePart.Video -> url
        is UIMessagePart.Document -> url
        else -> null
    }
    if (url != null && url.startsWith("data:")) return (url.length - url.indexOf(',') - 1).toLong() to false
    if (usesFileData(provider, this)) {
        return FILE_DATA_PART_BYTES to false
    }
    return when (val part = this) {
        is UIMessagePart.Image -> {
            if (!part.url.startsWith("file://")) {
                // data URL 已经是 base64，直接按字符串长度算
                part.url.length.toLong() to false
            } else {
                val passthrough = part.isVisualBookImagePart()
                val bytes = files.imageBase64Bytes(part.url, exact, passthrough) ?: return 0L to false
                bytes to (!exact && !passthrough)
            }
        }

        is UIMessagePart.Video -> files.rawFileBytes(part.url)

        is UIMessagePart.Audio -> files.rawFileBytes(part.url)

        // 非 PDF 文档会走本地解析成文本，体积取决于解析结果，这里按原文件大小估算
        is UIMessagePart.Document -> files.rawFileBytes(part.url)

        else -> 0L to false
    }
}

private fun RequestFiles.rawFileBytes(url: String): Pair<Long, Boolean> {
    if (!url.startsWith("file://")) return 0L to false
    // Base64 膨胀 4/3
    return ((length(url) + 2) / 3 * 4) to false
}
