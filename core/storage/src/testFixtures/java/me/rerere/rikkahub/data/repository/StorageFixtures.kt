package me.rerere.rikkahub.data.repository

import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.model.HistoryOriginal
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.db.migrations.Migration_41_42
import me.rerere.rikkahub.data.db.migrations.decodeNodeMessages
import kotlin.uuid.Uuid

/** App integration tests run the real repository against the provided file SQLite connection.
 * Keep driver injection, the v1 comparison writer and raw SQL out of the release API. */
fun sqliteRepository(
    conversationDAO: ConversationDAO,
    messageNodeDAO: MessageNodeDAO,
    favoriteDAO: FavoriteDAO,
    database: () -> SupportSQLiteDatabase,
    encode: (HistoryOriginal) -> String,
    toolOutputStore: ToolOutputStore,
    transactionRunner: suspend (suspend () -> Any?) -> Any?,
) = ConversationRepository(conversationDAO, messageNodeDAO, favoriteDAO,
    OriginalHistory(database, encode), null, toolOutputStore, transactionRunner)

fun migrateFrozenHistory(db: SupportSQLiteDatabase) = Migration_41_42 { it }.migrate(db)
fun legacyMessages(row: MessageNodeEntity) = decodeNodeMessages(row)
fun nodeUpdateCount(previous: Conversation?, current: Conversation) = planNodeWrites(previous, current).updates.size

class LegacyWrites(val inserts: List<MessageNodeEntity>, val updates: List<MessageNodeEntity>, val removedNodeIds: Set<Uuid>) {
    suspend fun applyTo(dao: MessageNodeDAO, id: String, remove: suspend (List<Uuid>) -> Unit) =
        ConversationNodeWrites(inserts, updates, removedNodeIds).applyTo(dao, id, remove)
}
