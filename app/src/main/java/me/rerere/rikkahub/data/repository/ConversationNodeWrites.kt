package me.rerere.rikkahub.data.repository

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.validateHistory
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import kotlin.uuid.Uuid

internal class ConversationCommit(
    val committedNodeIds: Set<Uuid>,
    val removedNodeIds: Set<Uuid>,
    val conversation: Conversation,
) {
    val nodesChanged get() = committedNodeIds.isNotEmpty() || removedNodeIds.isNotEmpty()
}

internal class ConversationNodeWrites(
    val inserts: List<MessageNodeEntity>,
    val updates: List<MessageNodeEntity>,
    val removedNodeIds: Set<Uuid>,
)

/** Execute this delta inside the caller's existing Room transaction, including favorite cleanup. */
internal suspend fun ConversationNodeWrites.applyTo(
    messageNodeDAO: MessageNodeDAO,
    id: String,
    removeFavorites: suspend (List<Uuid>) -> Unit,
) {
    removedNodeIds.chunked(500).forEach { removed ->
        check(messageNodeDAO.deleteInConversation(id, removed.map { it.toString() }) == removed.size) {
            "Stored nodes changed before removal"
        }
        removeFavorites(removed)
    }
    for (row in updates) {
        check(messageNodeDAO.updateInConversation(id, row.id, row.nodeIndex, row.messages, row.selectIndex) == 1) {
            "Stored node missing from conversation"
        }
    }
    if (inserts.isNotEmpty()) messageNodeDAO.insertAll(inserts)
}

internal fun encodeNodeMessages(messages: List<UIMessage>): String =
    JsonInstant.encodeToString(messages).replaceLoneSurrogates()

internal fun planNodeWrites(
    previous: Conversation?,
    current: Conversation,
    rewriteKnown: Boolean = false,
    originals: Boolean = false,
    encode: (List<UIMessage>) -> String = ::encodeNodeMessages,
): ConversationNodeWrites {
    require(previous == null || previous.id == current.id) { "Unrelated conversation baseline" }
    val oldNodes = previous?.messageNodes.orEmpty()
    if (originals) {
        oldNodes.validateHistory()
        current.messageNodes.validateHistory()
    } else {
        require(oldNodes.none { it.candidates != null } && current.messageNodes.none { it.candidates != null }) {
            "Cannot write original history to an aggregate database"
        }
    }
    val positions = HashMap<Uuid, Int>(oldNodes.size)
    oldNodes.forEachIndexed { index, node ->
        require(positions.put(node.id, index) == null) { "Duplicate stored node" }
    }
    val conversationId = current.id.toString()
    val inserts = mutableListOf<MessageNodeEntity>()
    val updates = mutableListOf<MessageNodeEntity>()
    val seen = HashSet<Uuid>(current.messageNodes.size)
    current.messageNodes.forEachIndexed { index, node ->
        require(seen.add(node.id)) { "Duplicate current node" }
        val oldIndex = positions.remove(node.id)
        if (!rewriteKnown && oldIndex == index) {
            val old = oldNodes[index]
            // Favorites live in a separate table. finishGeneration copies even unchanged messages.
            if (old === node) return@forEachIndexed
            if (old.selectIndex == node.selectIndex) {
                val same = if (originals) {
                    old.candidates!!.map { it.id } == node.candidates!!.map { it.id }
                } else old.messages.sameStoredMessages(node.messages)
                if (same) return@forEachIndexed
            }
        }
        val row = MessageNodeEntity(
            id = node.id.toString(),
            conversationId = conversationId,
            nodeIndex = index,
            messages = node.candidates?.let { list -> JsonInstant.encodeToString(list.map { it.id }) }
                ?: encode(node.messages),
            selectIndex = node.selectIndex,
        )
        if (oldIndex == null) inserts.add(row) else updates.add(row)
    }
    return ConversationNodeWrites(inserts, updates, positions.keys.toSet())
}

private fun List<UIMessage>.sameStoredMessages(other: List<UIMessage>): Boolean {
    if (this === other) return true
    if (size != other.size) return false
    return indices.all { index ->
        val before = this[index]
        val after = other[index]
        // isSynthetic belongs to request preparation, not the serialized UIMessage.
        before == after || before.isSynthetic != after.isSynthetic && before.copy(isSynthetic = after.isSynthetic) == after
    }
}
