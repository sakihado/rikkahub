package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.validateHistory
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

/** A directory, all of its candidates and their originals are one snapshot. Never skip a page. */
internal fun MessageNodeEntity.readNode(
    position: Int,
    originals: Map<Uuid, Map<Uuid, HistoryCandidate>>,
    favorites: Set<Uuid> = emptySet(),
): MessageNode {
    check(nodeIndex == position) { "Incomplete node order" }
    val key = Uuid.parse(id)
    val candidates = originals.getValue(key)
    val order = JsonInstant.decodeFromString<List<Uuid>>(messages)
    check(order.size == candidates.size) { "Incomplete candidate directory" }
    return MessageNode(id = key, candidates = order.map(candidates::getValue), selectIndex = selectIndex, isFavorite = key in favorites)
}

internal suspend fun readConversationNodes(
    favoriteNodeIds: Set<Uuid>,
    originals: Map<Uuid, Map<Uuid, HistoryCandidate>>,
    readPage: suspend (limit: Int, offset: Int) -> List<MessageNodeEntity>,
): List<MessageNode> {
    val nodes = mutableListOf<MessageNode>()
    while (true) {
        val page = readPage(64, nodes.size)
        if (page.isEmpty()) break
        for (entity in page) nodes.add(entity.readNode(nodes.size, originals, favoriteNodeIds))
    }
    check(nodes.size == originals.size)
    nodes.validateHistory()
    return nodes
}
