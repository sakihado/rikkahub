package me.rerere.rikkahub.data.model

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.OriginalSite
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UserOrigin
import kotlin.uuid.Uuid

/** Historical document, not a response or an execution. Ranges are attribution only. */
@Serializable
@SerialName("imported")
data class ImportedMaterial(
    override val id: Uuid,
    val role: MessageRole,
    val origin: UserOrigin?,
    val parts: List<UIMessagePart>,
    val created: LocalDateTime,
    val finished: LocalDateTime?,
    val reason: AssistantStopReason?,
    val segments: List<ExecutionSegment>,
    val modelId: Uuid?,
    val model: ModelSnapshot?,
    val usage: TokenUsage?,
    val duration: Long?,
    val annotations: List<UIMessageAnnotation>,
) : HistoryOriginal {
    override val at get() = created.toInstant(TimeZone.currentSystemDefault())

    init {
        require(parts.filterIsInstance<UIMessagePart.Tool>().all { it.retired || it.isExecuted })
        require(reason != AssistantStopReason.RUNNING && reason != AssistantStopReason.AWAITING_APPROVAL)
    }

    internal fun row() = UIMessage(
        id, role, parts, annotations, created, finished, modelId, model,
        usage = usage, generationTimeMs = duration, executionSegments = segments,
        committedPartCount = parts.size, stopReason = reason,
        originalSite = OriginalSite(id, null, origin = origin, imported = true),
    )
}
