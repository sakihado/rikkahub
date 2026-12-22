package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity

@Dao
interface MessageNodeDAO {
    // 使用与 messages 相同的 JSON 编码，保守保留所有分支中出现的 URL。
    @Query("SELECT EXISTS(SELECT 1 FROM message_node WHERE instr(messages, :encodedFileUrl) > 0)")
    suspend fun hasFileReference(encodedFileUrl: String): Boolean

    // 限定单会话检查所有分支及未解码原始行中的工具输出归档 ID。
    @Query(
        "SELECT EXISTS(SELECT 1 FROM message_node " +
            "WHERE conversation_id = :conversationId AND instr(messages, :encodedArchiveId) > 0)"
    )
    suspend fun hasArchiveReference(conversationId: String, encodedArchiveId: String): Boolean

    @Query("SELECT * FROM message_node WHERE conversation_id = :conversationId ORDER BY node_index ASC")
    suspend fun getNodesOfConversation(conversationId: String): List<MessageNodeEntity>

    @Query(
        "SELECT * FROM message_node WHERE conversation_id = :conversationId " +
            "ORDER BY node_index ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getNodesOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int
    ): List<MessageNodeEntity>

    @Insert
    suspend fun insertAll(nodes: List<MessageNodeEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(node: MessageNodeEntity)

    @Update
    suspend fun update(node: MessageNodeEntity)

    @Query(
        "UPDATE message_node SET node_index = :position, messages = :messages, select_index = :selection " +
            "WHERE conversation_id = :conversationId AND id = :id"
    )
    suspend fun updateInConversation(
        conversationId: String,
        id: String,
        position: Int,
        messages: String,
        selection: Int,
    ): Int

    @Query("DELETE FROM message_node WHERE conversation_id = :conversationId AND id IN (:ids)")
    suspend fun deleteInConversation(conversationId: String, ids: List<String>): Int

    @Query("SELECT MAX(node_index) FROM message_node WHERE conversation_id = :conversationId")
    suspend fun lastPosition(conversationId: String): Int?

    @Query("DELETE FROM message_node WHERE conversation_id = :conversationId")
    suspend fun deleteByConversation(conversationId: String)

    @Query("DELETE FROM message_node WHERE id = :nodeId")
    suspend fun deleteById(nodeId: String)

    // 消息节点数（重新生成的分支不另算）
    @Query("SELECT COUNT(*) FROM message_node")
    suspend fun countAll(): Int
}
