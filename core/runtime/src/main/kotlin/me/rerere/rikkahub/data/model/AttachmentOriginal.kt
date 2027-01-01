package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessagePart

private const val OMITTED_KEY = "omitted"
private const val OMITTED_BYTES_KEY = "omitted_bytes"

/** 清除某个部件上的省略标记（点单张恢复） */
fun UIMessagePart.restoreAttachment(): UIMessagePart {
    val meta = metadata ?: return this
    if (OMITTED_KEY !in meta && OMITTED_BYTES_KEY !in meta) return this
    val cleaned = JsonObject(meta.filterKeys { it != OMITTED_KEY && it != OMITTED_BYTES_KEY }).takeUnless { it.isEmpty() }
    return when (this) {
        is UIMessagePart.Image -> copy(metadata = cleaned)
        is UIMessagePart.Video -> copy(metadata = cleaned)
        is UIMessagePart.Audio -> copy(metadata = cleaned)
        is UIMessagePart.Document -> copy(metadata = cleaned)
        else -> this
    }
}
