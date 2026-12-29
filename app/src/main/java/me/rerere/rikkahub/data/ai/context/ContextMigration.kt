package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant

/** v36 already has a JSON column. Bind old ID/count ranges to canonical parts once on load. */
internal fun readContext(raw: String, nodes: List<MessageNode>): ConversationContext {
    val legacy = ConversationContextPolicy(keepRecentAgentSteps = 2)
    if (raw.isBlank()) return ConversationContext(policy = legacy)
    val state = JsonInstant.decodeFromString<ConversationContext>(raw)
    // Never reinterpret an unversioned v1 coordinate as an original or a display offset.
    if (nodes.firstOrNull()?.candidates != null) return state
    if (state.checkpoints.none { it.replaced == null } && state.trimmed.none { it.version == null }) return state
    val messages = nodes.flatMap { it.messages }.associateBy(UIMessage::id)
    val checkpoints = state.checkpoints.mapNotNull { entry ->
        if (entry.replaced != null) return@mapNotNull entry
        val covered = entry.covered.map { range ->
            val source = messages[range.id] ?: return@mapNotNull null
            if (source.parts.size != range.partCount) return@mapNotNull null
            range.copy(version = source.version())
        }
        val batch = entry.batch?.let { batch ->
            val reply = messages[batch.replyId] ?: return@mapNotNull null
            if (batch.throughParts !in 1 until reply.parts.size) return@mapNotNull null
            batch.copy(version = reply.version(batch.throughParts), userVersion = messages[batch.userId]?.version() ?: return@mapNotNull null)
        }
        entry.copy(covered = covered, batch = batch, replaced = entry.slices())
    }
    val trimmed = state.trimmed.mapNotNullTo(mutableSetOf()) { ref ->
        val part = messages[ref.messageId]?.parts?.getOrNull(ref.partIndex) ?: return@mapNotNullTo null
        if (part.callId != ref.toolCallId) return@mapNotNullTo null
        ref.copy(version = ref.version ?: part.version())
    }
    return state.copy(checkpoints = checkpoints, trimmed = trimmed)
}
