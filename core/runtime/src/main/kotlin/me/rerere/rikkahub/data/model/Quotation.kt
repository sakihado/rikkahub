package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessagePart

fun UIMessagePart.asQuotation(): UIMessagePart = if (this is UIMessagePart.Tool) {
    copy(retired = true, interactionId = null, executionScope = null, delegation = null)
} else this
