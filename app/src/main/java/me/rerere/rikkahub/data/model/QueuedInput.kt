package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/** A personal input accepted for a future turn. No permissions, execution or model are restored. */
@Serializable
data class QueuedInput(
    val id: Uuid, val parts: List<UIMessagePart>, val answer: Boolean,
    val searchOnly: Boolean = false,
) {
    init { require(!searchOnly || answer) }
}
