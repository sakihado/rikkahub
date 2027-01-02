package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.db.entity.FavoriteEntity
import me.rerere.rikkahub.data.model.FavoriteType
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.data.repository.NodeFavoriteAdapter

/** One writer for chat toggles and list operations. The list keeps the exact removed row for
 * undo; a newer favorite or a deleted node takes precedence over a delayed snackbar action. */
internal class ConversationFavorites(
    private val chat: FavoriteChanges,
    private val rows: FavoriteRepository,
) {
    fun list() = rows.listByType(FavoriteType.NODE)

    suspend fun setListed(row: FavoriteEntity, restore: Boolean): Boolean {
        val ref = NodeFavoriteAdapter.decodeRef(row) ?: return false
        if (row.refKey != NodeFavoriteAdapter.buildRefKey(ref.conversationId.toString(), ref.nodeId.toString())) return false
        return chat.changeFavorite(ref.conversationId, ref.nodeId) {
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
