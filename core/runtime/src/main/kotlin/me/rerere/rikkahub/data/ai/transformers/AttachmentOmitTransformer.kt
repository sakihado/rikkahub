package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.ui.AttachmentBudgetMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.projectParts
import me.rerere.ai.util.attachmentLabel
import me.rerere.ai.util.isOmitted
import me.rerere.rikkahub.utils.formatBytes

/**
 * 把「压缩附件」标记过的部件替换成一行占位文本。
 *
 * 必须排在 文档解析、视觉书转换与 OCR 之前，否则：
 * - 已省略的 PDF 每轮都会被重新解析一遍（几百页很贵）
 * - 已省略的图片仍会触发一次 OCR 请求，而且图片会被换成文本，后面就再也找不到它
 */
internal fun omitAttachments(messages: List<UIMessage>): List<UIMessage> = messages.map { message ->
    if (message.parts.none { it.hasOmittedAttachment() }) {
        message
    } else {
        message.projectParts(message.parts.map(::omit)) { index ->
            index.takeUnless { message.parts[it].isOmitted() }
        }
    }
}

private fun omit(part: UIMessagePart): UIMessagePart {
    if (part is UIMessagePart.Tool) {
        if (part.output.none { it.hasOmittedAttachment() }) return part
        return part.copy(output = part.output.map(::omit))
    }
    if (!part.isOmitted()) return part

    val size = part.metadataAs<AttachmentBudgetMetadata>()?.omittedBytes
    return UIMessagePart.Text(
        text = attachmentMarker(part.attachmentLabel(), size),
        // 保留标记，界面据此渲染「可恢复」的占位
        metadata = part.metadata,
    )
}

private fun UIMessagePart.hasOmittedAttachment(): Boolean = when (this) {
    is UIMessagePart.Tool -> output.any { it.hasOmittedAttachment() }
    else -> isOmitted()
}

internal fun attachmentMarker(label: String, size: Long?): String {
    val sizeText = size?.takeIf { it > 0 }?.let { "，约 ${it.formatBytes()}" }.orEmpty()
    return "[附件已省略: $label$sizeText]"
}
