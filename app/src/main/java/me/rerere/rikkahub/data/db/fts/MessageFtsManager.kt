package me.rerere.rikkahub.data.db.fts

import me.rerere.rikkahub.data.model.originalRows
import android.util.Log
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import java.time.Instant

data class MessageSearchResult(
    val nodeId: String,
    val messageId: String,
    val conversationId: String,
    val title: String,
    val updateAt: Instant,
    val snippet: String,
)

enum class MessageSearchSort(val orderBy: String) {
    RELEVANCE("message_fts.rank, conversation.update_at DESC"),
    NEWEST_FIRST("conversation.update_at DESC, message_fts.rank"),
    OLDEST_FIRST("conversation.update_at ASC, message_fts.rank"),
}

private const val TAG = "MessageFtsManager"

/**
 * 建立消息索引用到的表，每次打开数据库时调用。
 *
 * message_fts 是 FTS5 虚表，除 rowid 外的列都无法用索引定位，按 conversation_id 删除会扫描全部消息；
 * 所以另用普通表 message_fts_rowid 记录每行索引属于哪个会话，按会话增删都先经它查出 rowid。
 * title、update_at 两列已不再写入，搜索时从 conversationentity 读取，保留只是为了已有索引不用重建。
 */
internal fun createMessageFtsTables(db: SupportSQLiteDatabase) {
    db.execSQL(
        """
        CREATE VIRTUAL TABLE IF NOT EXISTS message_fts USING fts5(
            text,
            node_id UNINDEXED,
            message_id UNINDEXED,
            conversation_id UNINDEXED,
            title UNINDEXED,
            update_at UNINDEXED,
            tokenize = 'simple'
        )
        """.trimIndent()
    )
    val hasRowidTable = db.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'message_fts_rowid'")
        .use { it.moveToFirst() }
    if (hasRowidTable) return
    db.beginTransaction()
    try {
        db.execSQL("CREATE TABLE message_fts_rowid(fts_rowid INTEGER PRIMARY KEY, conversation_id TEXT NOT NULL)")
        db.execSQL("CREATE INDEX index_message_fts_rowid_conversation_id ON message_fts_rowid(conversation_id)")
        // 旧版本建好的索引只需补上对应关系，读一遍 message_fts 的内容表，不用重新分词
        db.execSQL(
            "INSERT INTO message_fts_rowid(fts_rowid, conversation_id) SELECT rowid, conversation_id FROM message_fts"
        )
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
}

private class IndexedMessage(val rowid: Long, val nodeId: String, val text: String)

class MessageFtsManager(private val database: AppDatabase) {

    private val db get() = database.openHelper.writableDatabase

    /** Insert this marker inside the transaction that changed the message rows, never afterwards. */
    internal fun markPending(conversationId: String) {
        db.execSQL(
            "INSERT OR IGNORE INTO message_fts_pending(conversation_id) VALUES (?)",
            arrayOf(conversationId),
        )
    }

    /** Incremental FTS diff. Only the caller holding a current Room snapshot may acknowledge work. */
    suspend fun indexConversation(conversation: Conversation) = database.withTransaction {
        indexConversationInTransaction(conversation.id.toString(), conversation.messageNodes)
    }

    internal fun indexConversationInTransaction(conversationId: String, nodes: List<MessageNode>) {
        val indexed = HashMap<String, IndexedMessage>()
        val stale = mutableListOf<Long>()
        db.query(
            """
            SELECT f.rowid, f.node_id, f.message_id, f.text
            FROM message_fts_rowid AS r JOIN message_fts AS f ON f.rowid = r.fts_rowid
            WHERE r.conversation_id = ?
            """.trimIndent(),
            arrayOf(conversationId)
        ).use {
            while (it.moveToNext()) {
                val row = IndexedMessage(it.getLong(0), it.getString(1), it.getString(3))
                if (indexed.putIfAbsent(it.getString(2), row) != null) stale.add(row.rowid)
            }
        }
        nodes.forEach { node ->
            val nodeId = node.id.toString()
            // Search hits address originals. An excluded supplement cannot leak through an answer snippet.
            val rows = node.candidates?.flatMap { it.originalRows() } ?: node.messages
            rows.forEach { message ->
                val text = message.extractFtsText()
                val existing = indexed.remove(message.id.toString())
                if (existing != null && existing.nodeId == nodeId && existing.text == text) return@forEach
                existing?.let { stale.add(it.rowid) }
                if (text.isNotBlank()) {
                    db.execSQL(
                        "INSERT INTO message_fts(text, node_id, message_id, conversation_id) VALUES (?, ?, ?, ?)",
                        arrayOf(text, nodeId, message.id.toString(), conversationId)
                    )
                    db.execSQL(
                        "INSERT OR REPLACE INTO message_fts_rowid(fts_rowid, conversation_id) VALUES (last_insert_rowid(), ?)",
                        arrayOf(conversationId)
                    )
                }
            }
        }
        indexed.values.forEach { stale.add(it.rowid) }
        stale.forEach { rowid ->
            db.execSQL("DELETE FROM message_fts WHERE rowid = ?", arrayOf(rowid))
            db.execSQL("DELETE FROM message_fts_rowid WHERE fts_rowid = ?", arrayOf(rowid))
        }
    }

    internal fun acknowledgeIndex(conversationId: String) {
        db.execSQL("DELETE FROM message_fts_pending WHERE conversation_id = ?", arrayOf(conversationId))
    }

    internal fun pendingConversationIds(): List<String> = db.query(
        "SELECT conversation_id FROM message_fts_pending ORDER BY conversation_id"
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    internal fun hasPendingIndex(conversationId: String): Boolean = db.query(
        "SELECT 1 FROM message_fts_pending WHERE conversation_id = ?",
        arrayOf(conversationId),
    ).use { it.moveToFirst() }

    internal fun deleteConversationInTransaction(conversationId: String) {
        db.execSQL(
            "DELETE FROM message_fts WHERE rowid IN (SELECT fts_rowid FROM message_fts_rowid WHERE conversation_id = ?)",
            arrayOf(conversationId)
        )
        db.execSQL("DELETE FROM message_fts_rowid WHERE conversation_id = ?", arrayOf(conversationId))
        acknowledgeIndex(conversationId)
    }

    suspend fun deleteConversation(conversationId: String) = database.withTransaction {
        deleteConversationInTransaction(conversationId)
    }

    // Clearing and scheduling are atomic: a cancelled rebuild must not leave a clean-looking empty index.
    internal suspend fun scheduleRebuild() = database.withTransaction {
        db.execSQL("DELETE FROM message_fts")
        db.execSQL("DELETE FROM message_fts_rowid")
        db.execSQL("INSERT OR IGNORE INTO message_fts_pending(conversation_id) SELECT id FROM ConversationEntity")
        pendingConversationIds()
    }

    suspend fun search(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        // 只搜这些助手的对话，null 表示不限
        assistantIds: Collection<String>? = null,
        forModel: Boolean = false,
        originals: Boolean = false,
        conversationIds: Collection<String>? = null,
    ): List<MessageSearchResult> = withContext(Dispatchers.IO) {
        val results = mutableListOf<MessageSearchResult>()
        if (conversationIds?.isEmpty() == true || (forModel && assistantIds == null) || assistantIds?.isEmpty() == true) return@withContext results
        val matchQuery = buildFtsMatchQuery(keyword, ::simpleQuery) ?: return@withContext results
        val assistantFilter = if (assistantIds != null) {
            "AND conversation.assistant_id IN (${assistantIds.joinToString { "?" }})"
        } else {
            ""
        }
        val conversationFilter = if (conversationIds == null) "" else
            "AND conversation.id IN (${conversationIds.joinToString { "?" }})"
        // Keep user search complete. Hide excluded matches before ranking/limiting model results.
        // Empty context_state is the v36 legacy default; fail closed for malformed records.
        val originalVisibility = if (forModel && originals) """
            AND EXISTS (
                SELECT 1 FROM message_node n
                JOIN history_candidate c ON c.conversation_id = n.conversation_id AND c.node_id = n.id
                LEFT JOIN history_original o ON o.conversation_id = c.conversation_id AND o.candidate_id = c.id
                    AND o.id = message_fts.message_id
                WHERE n.id = message_fts.node_id AND n.conversation_id = conversation.id
                AND json_extract(n.messages, '$[' || n.select_index || ']') = c.id
                AND (o.id IS NOT NULL OR c.id = message_fts.message_id)
                AND NOT EXISTS (SELECT 1 FROM json_each(conversation.context_state, '$.excludedMessages') h WHERE h.value = c.id)
                AND (c.question_id IS NULL OR json_extract(o.payload, '$.type') != 'input' OR EXISTS (
                    SELECT 1 FROM message_node q WHERE q.conversation_id = conversation.id
                    AND json_extract(q.messages, '$[' || q.select_index || ']') = c.question_id
                    AND NOT EXISTS (SELECT 1 FROM json_each(conversation.context_state, '$.excludedMessages') h WHERE h.value = c.question_id)
                ))
            )
        """.trimIndent() else ""
        val visibility = if (forModel) """
            AND conversation.data_scope_id = conversation.assistant_id
            AND CASE
                WHEN conversation.context_state = '' THEN 1
                WHEN json_valid(conversation.context_state) THEN NOT EXISTS (
                    SELECT 1 FROM json_each(conversation.context_state, '$.excludedMessages') AS hidden
                    WHERE hidden.value = message_fts.message_id
                )
                ELSE 0
            END
        """.trimIndent() else ""
        // 标题和更新时间以会话表为准，改标题、发消息都不用改写索引
        val cursor = db.query(
            """
            SELECT message_fts.node_id, message_fts.message_id, message_fts.conversation_id,
                   conversation.title, conversation.update_at,
                   simple_snippet(message_fts, 0, '[', ']', '...', 30) AS snippet
            FROM message_fts
            JOIN conversationentity AS conversation ON conversation.id = message_fts.conversation_id
            WHERE message_fts.text MATCH ?
            AND NOT EXISTS (
                SELECT 1 FROM message_fts_pending p WHERE p.conversation_id = conversation.id
            )
            $assistantFilter
            $conversationFilter
            $visibility
            $originalVisibility
            ORDER BY ${sort.orderBy}
            LIMIT 50
            """.trimIndent(),
            arrayOf(matchQuery, *assistantIds.orEmpty().toTypedArray(), *conversationIds.orEmpty().toTypedArray())
        )
        Log.i(TAG, "search: $keyword")
        cursor.use {
            while (it.moveToNext()) {
                results.add(
                    MessageSearchResult(
                        nodeId = it.getString(0),
                        messageId = it.getString(1),
                        conversationId = it.getString(2),
                        title = it.getString(3),
                        updateAt = Instant.ofEpochMilli(it.getLong(4)),
                        snippet = it.getString(5),
                    )
                )
            }
        }
        results
    }

    // simple 扩展生成的查询，带拼音展开和前缀匹配
    private fun simpleQuery(text: String): String =
        db.query(
            "SELECT simple_query(?)",
            arrayOf(text)
        ).use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
}

private val QUERY_RUN = Regex("[A-Za-z0-9]+|[^\\sA-Za-z0-9]+")

// 中文片段各字之间最多允许夹几个额外的字（如标点、“的”），再大就容易把散落各处的字也算作命中
private const val CJK_NEAR_SLACK = 2

/**
 * 把搜索词拼成 FTS5 查询，各段之间用 AND 连接：
 * 英文和数字交给 [asciiQuery]（simple_query，支持拼音和前缀匹配）；
 * 索引按单字切分中文，所以中文等其他字符的连续片段拆成单字，用 NEAR 要求它们挨得足够近，
 * 效果接近按词匹配，又不需要 jieba 词典。
 * 没有可搜索的内容时返回 null。
 */
internal fun buildFtsMatchQuery(keyword: String, asciiQuery: (String) -> String): String? {
    val terms = QUERY_RUN.findAll(keyword).mapNotNull { match ->
        val text = match.value
        val term = if (text.first().isAsciiLetterOrDigit()) asciiQuery(text) else nearQuery(text)
        term.takeIf { it.isNotBlank() }
    }.toList()
    return terms.takeIf { it.isNotEmpty() }?.joinToString(" AND ")
}

private fun nearQuery(text: String): String {
    val chars = text.codePoints().toArray().map { "\"${String(Character.toChars(it)).replace("\"", "\"\"")}\"" }
    if (chars.size == 1) return chars.single()
    return "NEAR(${chars.joinToString(" ")}, ${chars.size - 2 + CJK_NEAR_SLACK})"
}

private fun Char.isAsciiLetterOrDigit(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

private fun UIMessage.extractFtsText(): String =
    parts.filterIsInstance<UIMessagePart.Text>()
        .joinToString("\n") { it.text }
        .take(10_000)
        // 落单的代理字符会被 SQLite 和下一个字符拼在一起，存进去的内容和这里算出来的永远对不上
        .replaceLoneSurrogates()
