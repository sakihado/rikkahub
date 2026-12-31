package me.rerere.rikkahub.ui.pages.favorite

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import me.rerere.rikkahub.data.db.entity.FavoriteEntity
import me.rerere.rikkahub.data.repository.NodeFavoriteAdapter
import me.rerere.rikkahub.service.ConversationFavorites
import kotlin.uuid.Uuid

data class NodeFavoriteListItem(
    val id: String,
    internal val row: FavoriteEntity,
    val conversationId: Uuid,
    val nodeId: Uuid,
    val conversationTitle: String,
    val preview: String,
    val createdAt: Long,
)

class FavoriteVM internal constructor(
    private val favorites: ConversationFavorites,
) : ViewModel() {
    val nodeFavorites = favorites.list()
        .map { favorites ->
            favorites.mapNotNull { entity ->
                val ref = NodeFavoriteAdapter.decodeRef(entity) ?: return@mapNotNull null
                val meta = NodeFavoriteAdapter.decodeMeta(entity)

                NodeFavoriteListItem(
                    id = entity.id,
                    row = entity,
                    conversationId = ref.conversationId,
                    nodeId = ref.nodeId,
                    conversationTitle = meta?.title.orEmpty(),
                    preview = meta?.previewText ?: "",
                    createdAt = entity.createdAt,
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    suspend fun removeFavorite(item: NodeFavoriteListItem) = favorites.setListed(item.row, restore = false)

    suspend fun restoreFavorite(item: NodeFavoriteListItem) = favorites.setListed(item.row, restore = true)
}
