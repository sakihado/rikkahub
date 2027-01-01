package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.AttachmentBudgetMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.AttachmentSize
import me.rerere.ai.util.RequestFiles
import me.rerere.ai.util.isAttachmentPart
import me.rerere.ai.util.isOmitted

/** Never drop an external link, an unavailable local original or a signed media part. */
internal fun UIMessagePart.canOmitAttachment(files: RequestFiles): Boolean =
    metadata.isNullOrEmpty() && hasAttachmentOriginal(files)

internal fun UIMessagePart.hasAttachmentOriginal(files: RequestFiles): Boolean {
    val uri = when (this) {
        is UIMessagePart.Image -> url
        is UIMessagePart.Video -> url
        is UIMessagePart.Audio -> url
        is UIMessagePart.Document -> url
        else -> return false
    }
    return uri.startsWith("data:") || uri.startsWith("file:") && files.isRegularFile(uri) == true
}

fun UIMessage.hasOmittedAttachments(): Boolean =
    parts.any { it.isAttachmentPart() && it.isOmitted() }

/** Apply an explicit omission only at the original coordinates selected by the plan. */
internal fun UIMessage.omitAttachments(targets: List<AttachmentSize>): UIMessage {
    val sizes = targets.associate { it.partIndex to it.bytes }
    return copy(parts = parts.mapIndexed { index, part -> sizes[index]?.let { part.withOmission(it) } ?: part })
}

internal fun UIMessagePart.withOmission(bytes: Long): UIMessagePart {
    val extra = AttachmentBudgetMetadata(omitted = true, omittedBytes = bytes).toMetadata()
    val merged = JsonObject(metadata.orEmpty() + extra)
    return when (this) {
        is UIMessagePart.Image -> copy(metadata = merged)
        is UIMessagePart.Video -> copy(metadata = merged)
        is UIMessagePart.Audio -> copy(metadata = merged)
        is UIMessagePart.Document -> copy(metadata = merged)
        else -> this
    }
}
