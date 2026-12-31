package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.db.entity.FavoriteEntity
import me.rerere.rikkahub.data.model.FavoriteType
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.data.repository.NodeFavoriteAdapter
import kotlin.uuid.Uuid

/** One writer for chat toggles and list operations. The list keeps the exact removed row for
 * undo; a newer favorite or a deleted node takes precedence over a delayed snackbar action. */
internal class ConversationFavorites(
    private val sessions: ConversationSessionManager,
    private val rows: FavoriteRepository,
) {
    fun list() = rows.listByType(FavoriteType.NODE)

    suspend fun toggle(conversationId: Uuid, nodeId: Uuid) {
        sessions.withSession(conversationId) { session ->
            session.changeFavorite(nodeId) { target ->
                if (target == null) return@changeFavorite null
                val remove = rows.isNodeFavorited(conversationId, nodeId)
                if (remove) rows.removeNodeFavorite(conversationId, nodeId) else rows.addNodeFavorite(target)
                !remove
            }
        }
    }

    suspend fun setListed(row: FavoriteEntity, restore: Boolean): Boolean {
        val ref = NodeFavoriteAdapter.decodeRef(row) ?: return false
        if (row.refKey != NodeFavoriteAdapter.buildRefKey(ref.conversationId.toString(), ref.nodeId.toString())) return false
        return sessions.withSession(ref.conversationId) { session ->
            session.changeFavorite(ref.nodeId) {
                val current = rows.getByRefKey(row.refKey)
                if (restore) {
                    if (current != null || !rows.ownsNode(ref.conversationId, ref.nodeId)) return@changeFavorite null
                    rows.upsert(row)
                } else {
                    if (current != row || rows.deleteByRefKey(row.refKey) == 0) return@changeFavorite null
                }
                restore
            }
        }
    }
}
