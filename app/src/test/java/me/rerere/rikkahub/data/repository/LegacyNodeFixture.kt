package me.rerere.rikkahub.data.repository

import android.database.sqlite.SQLiteBlobTooBigException
import kotlinx.coroutines.CancellationException
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.db.migrations.decodeNodeMessages
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import kotlin.uuid.Uuid

/** Frozen v1 behavior for pre-cutover comparisons only. No production writer. */
internal suspend fun readLegacyNodes(
    forIndex: Boolean,
    favoriteNodeIds: Set<Uuid> = emptySet(),
    onSkipped: () -> Unit = {},
    readPage: suspend (limit: Int, offset: Int) -> List<MessageNodeEntity>,
): List<MessageNode> {
    val nodes = mutableListOf<MessageNode>()
    var offset = 0
    val pageSize = 64
    while (true) {
        val page = try {
            readPage(pageSize, offset)
        } catch (e: SQLiteBlobTooBigException) {
            if (forIndex) throw e
            e.printStackTrace()
            offset += pageSize
            continue
        } catch (e: CancellationException) {
            // CancellationException 是 IllegalStateException 的子类，必须先重新抛出，否则取消后会在事务内无限循环
            throw e
        } catch (e: IllegalStateException) {
            if (forIndex) throw e
            e.printStackTrace()
            offset += pageSize
            continue
        }
        if (page.isEmpty()) break
        page.forEach { entity ->
            val nodeId = Uuid.parseOrNull(entity.id)
            val messages = decodeNodeMessages(entity)
            if (nodeId == null || messages == null || entity.selectIndex !in messages.indices) {
                onSkipped()
                return@forEach
            }
            nodes.add(
                MessageNode(
                    id = nodeId,
                    messages = messages,
                    selectIndex = entity.selectIndex,
                    isFavorite = favoriteNodeIds.contains(nodeId)
                )
            )
        }
        // Advance by the number read, not the number decoded.
        offset += page.size
    }
    return nodes
}

internal fun encodeNodeMessages(messages: List<UIMessage>): String =
    JsonInstant.encodeToString(messages).replaceLoneSurrogates()

internal fun planLegacyWrites(
    previous: Conversation?,
    current: Conversation,
    rewriteKnown: Boolean = false,
    encode: (List<UIMessage>) -> String = ::encodeNodeMessages,
): ConversationNodeWrites {
    require(previous == null || previous.id == current.id) { "Unrelated conversation baseline" }
    val oldNodes = previous?.messageNodes.orEmpty()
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
                val same = old.messages.sameStoredMessages(node.messages)
                if (same) return@forEachIndexed
            }
        }
        val row = MessageNodeEntity(
            id = node.id.toString(),
            conversationId = conversationId,
            nodeIndex = index,
            messages = encode(node.messages),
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
