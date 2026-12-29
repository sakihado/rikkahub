package me.rerere.rikkahub.web.routes

import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.MessageContextStatus
import me.rerere.rikkahub.service.ConversationRevision
import me.rerere.rikkahub.service.ConversationStreamState
import me.rerere.rikkahub.service.TurnPreview
import me.rerere.rikkahub.web.dto.MessageNodeDto
import me.rerere.rikkahub.web.dto.MessagePreviewEvent
import me.rerere.rikkahub.web.dto.NodeCommitEvent
import me.rerere.rikkahub.web.dto.PreviewTarget
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.webView

internal fun TurnPreview.toEvent(base: ConversationRevision): MessagePreviewEvent {
    val node = base.conversation.messageNodes.lastOrNull { it.id == nodeId }
    val target = when {
        node == null -> PreviewTarget.APPEND
        node.currentMessage.id == messageId -> PreviewTarget.REPLACE
        else -> PreviewTarget.BRANCH
    }
    return MessagePreviewEvent(
        incarnation, base.commitSeq, turnId, nodeId.toString(), messageId.toString(), target, message.toDto(preview = true),
    )
}

/** One adjacent revision only. Structural edits or a different context tree need a snapshot. */
internal fun ConversationStreamState.commitSince(
    previous: ConversationRevision,
    keepPreview: Boolean,
): NodeCommitEvent? {
    if (revision.incarnation != previous.incarnation || revision.commitSeq != previous.commitSeq + 1) return null
    val before = previous.conversation
    val current = revision.conversation
    if (before.id != current.id || before.contextState != current.contextState) return null

    val old = before.messageNodes.mapTo(mutableSetOf()) { it.id }
    val ids = current.messageNodes.mapTo(mutableSetOf()) { it.id }
    if (old.size != before.messageNodes.size || ids.size != current.messageNodes.size) return null
    val retained = before.messageNodes.filter { it.id in ids }
    if (before.messageNodes.take(retained.size).map { it.id } != retained.map { it.id }) return null
    val history = ContextHistory(current)
    val scopes = me.rerere.rikkahub.data.ai.HistoryActionScopes(current)
    if (current.contextState.checkpoints.isNotEmpty() && history.checkpoints != ContextHistory(before).checkpoints) {
        return null
    }
    val changed = mutableListOf<MessageNodeDto>()
    val appended = mutableListOf<MessageNodeDto>()
    val statuses = mutableListOf<MessageContextStatus>()
    val refreshVersions = retained.size != old.size || retained.size != ids.size ||
        current.messageNodes.firstOrNull()?.candidates != null && history.branchVersion != ContextHistory(before).branchVersion
    current.messageNodes.forEachIndexed { index, node ->
        val prior = retained.getOrNull(index)
        when {
            prior == null -> appended += node.toDto(history, scopes, index)
            prior.id != node.id || prior.currentMessage.id != node.currentMessage.id -> return null
            prior != node -> {
                if (index < current.messageNodes.lastIndex) return null
                changed += node.toDto(history, scopes, index)
            }
            refreshVersions -> statuses += checkNotNull(history.statusFor(node.currentMessage.id))
        }
    }
    return NodeCommitEvent(
        incarnation = revision.incarnation,
        prevCommitSeq = previous.commitSeq,
        commitSeq = revision.commitSeq,
        delta = current.webView(isGenerating, history, changed, scopes),
        appended = appended,
        removedNodeIds = (old - ids).map { it.toString() },
        retainedContext = statuses,
        keepPreview = keepPreview,
        failed = failed,
    )
}
