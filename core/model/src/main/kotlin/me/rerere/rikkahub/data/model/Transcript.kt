package me.rerere.rikkahub.data.model

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** An authored revision or a preset, never evidence of a model request or a live tool. */
@Serializable
@SerialName("authored")
data class AuthoredText(
    val role: MessageRole,
    val parts: List<UIMessagePart>,
    val revised: Uuid? = null,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
) : HistoryOriginal {
    init { require(parts.filterIsInstance<UIMessagePart.Tool>().all { it.retired }) }
}

/** ACP reports visible blocks, not internal steps. Only changed blocks cross a permission fence. */
@Serializable
@SerialName("remote_observation")
data class RemoteObservation(
    val changes: Map<Int, UIMessagePart>,
    val created: LocalDateTime,
    val finished: LocalDateTime?,
    val reason: AssistantStopReason?,
    override val id: Uuid = Uuid.random(),
    override val at: Instant = Clock.System.now(),
) : HistoryOriginal {
    init {
        require(changes.values.filterIsInstance<UIMessagePart.Tool>().all { it.owner == ToolExecutionOwner.ACP_REMOTE_AGENT })
    }
}

fun HistoryCandidate.remoteTranscript(): UIMessage {
    val parts = mutableListOf<UIMessagePart>()
    for (item in originals) {
        require(item is RemoteObservation)
        for ((index, part) in item.changes.toSortedMap()) {
            if (index == parts.size) parts.add(part) else parts[index] = part
        }
    }
    val last = originals.last() as RemoteObservation
    return UIMessage(id, MessageRole.ASSISTANT, parts, createdAt = last.created, finishedAt = last.finished,
        committedPartCount = parts.size, stopReason = last.reason, translation = translation)
}
