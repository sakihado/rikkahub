package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/** Independent of assistant defaults and provider context windows. K means 1000 tokens. */
@Serializable
data class ConversationContextPolicy(
    val enabled: Boolean = true,
    val triggerTokens: Int = 272_000,
    val keepRecentAgentSteps: Int = 2,
)

@Serializable
data class TrimmedOutput(
    val messageId: Uuid,
    val toolCallId: String,
    val partIndex: Int,
    val bytes: Long,
)

/** One incremental range. The parent is included in the handoff, never sent a second time. */
@Serializable
data class ContextCheckpoint(
    val id: Uuid = Uuid.random(),
    val parentId: Uuid?,
    val covered: List<CoveredMessage>,
    val handoff: String,
    val batch: CompletedBatch? = null,
) {
    val anchorId: Uuid get() = batch?.replyId ?: covered.last().id
}

/** End of a committed tool batch within an append-only assistant message. */
@Serializable
data class CompletedBatch(
    val userId: Uuid,
    val replyId: Uuid,
    val throughParts: Int,
    val lastCallId: String,
)

@Serializable
data class CoveredMessage(val id: Uuid, val partCount: Int)

/** The transcript never contains maintenance events or disposable request previews. */
@Serializable
data class ConversationContext(
    val policy: ConversationContextPolicy = ConversationContextPolicy(),
    val checkpoints: List<ContextCheckpoint> = emptyList(),
    val trimmed: Set<TrimmedOutput> = emptySet(),
) {
    // Editing a parent invalidates all summaries derived from it, not unrelated branches.
    fun revise(id: Uuid, text: String?): ConversationContext {
        require(text == null || text.isNotBlank())
        val invalid = mutableSetOf(id)
        val retained = checkpoints.mapNotNull { checkpoint ->
            when {
                checkpoint.id == id -> text?.let { checkpoint.copy(handoff = it) }
                checkpoint.parentId in invalid -> {
                    invalid += checkpoint.id
                    null
                }
                else -> checkpoint
            }
        }
        return copy(checkpoints = retained)
    }

    fun restore(messageId: Uuid, toolCallId: String) = copy(
        trimmed = trimmed.filterNotTo(mutableSetOf()) { it.messageId == messageId && it.toolCallId == toolCallId },
    )
}
