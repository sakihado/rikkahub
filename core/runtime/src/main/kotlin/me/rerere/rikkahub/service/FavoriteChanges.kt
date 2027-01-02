package me.rerere.rikkahub.service

import kotlin.uuid.Uuid

/** Same serialized owner for the list and the chat, without exposing mutable sessions. */
class FavoriteChanges internal constructor(private val sessionManager: ConversationSessionManager) {
    suspend fun changeFavorite(
        id: Uuid, node: Uuid, persist: suspend (me.rerere.rikkahub.data.model.NodeFavoriteTarget?) -> Boolean?,
    ) = sessionManager.withSession(id) { it.changeFavorite(node, persist = persist) }
}
