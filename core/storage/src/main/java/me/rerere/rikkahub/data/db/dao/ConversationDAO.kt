package me.rerere.rikkahub.data.db.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.LightConversationEntity

data class DiagnosticCandidateRow(val id: String, val assistantId: String, val title: String, val config: String, val updateAt: Long)

private const val DIRECTORY_COLUMNS = """SELECT id, assistant_id AS assistantId, title, is_pinned AS isPinned,
    create_at AS createAt, update_at AS updateAt, folder_id AS folderId, preview FROM ConversationEntity"""

private const val VISIBLE_DIRECTORY = DIRECTORY_COLUMNS +
    " WHERE id NOT IN (SELECT conversation_id FROM conversation_archive)"

internal const val ARCHIVED_DIRECTORY = DIRECTORY_COLUMNS +
    " JOIN conversation_archive ON conversation_id = id ORDER BY archived_at DESC, id"
internal const val ARCHIVE_CONVERSATION =
    "INSERT OR IGNORE INTO conversation_archive(conversation_id, archived_at) VALUES (:id, :archivedAt)"
internal const val RESTORE_CONVERSATION = "DELETE FROM conversation_archive WHERE conversation_id = :id"

internal const val DIRECTORY_QUERY = VISIBLE_DIRECTORY + """
    AND (:folderId IS NULL OR folder_id = :folderId)
      AND (:assistantId IS NULL OR assistant_id = :assistantId)
      AND (:query = '' OR title LIKE '%' || :query || '%')
    ORDER BY is_pinned DESC, CASE WHEN :sortByCreateTime THEN create_at ELSE update_at END DESC, id"""

internal const val FOLDER_EXISTS_QUERY =
    "SELECT EXISTS(SELECT 1 FROM conversation_folder WHERE id = :folderId)"
internal const val LIVE_FOLDER_ID_QUERY =
    """SELECT CASE WHEN c.folder_id != '' AND EXISTS(SELECT 1 FROM conversation_folder f WHERE f.id = c.folder_id)
       THEN c.folder_id ELSE '' END FROM ConversationEntity c WHERE c.id = :id"""
internal const val UPDATE_FOLDER_ID_QUERY =
    """UPDATE conversationentity SET folder_id = :folderId
       WHERE id = :id AND (:folderId = '' OR EXISTS(SELECT 1 FROM conversation_folder WHERE id = :folderId))"""

@Dao
interface ConversationDAO {
    @Query("SELECT id, assistant_id AS assistantId, title, config, update_at AS updateAt FROM conversationentity WHERE id != :observer ORDER BY update_at DESC")
    suspend fun diagnosticCandidates(observer: String): List<DiagnosticCandidateRow>

    @Query(ARCHIVE_CONVERSATION)
    suspend fun archive(id: String, archivedAt: Long)

    @Query(RESTORE_CONVERSATION)
    suspend fun restore(id: String)

    @Query("SELECT EXISTS(SELECT 1 FROM conversation_archive WHERE conversation_id = :id)")
    suspend fun isArchived(id: String): Boolean

    @Query(ARCHIVED_DIRECTORY)
    fun archivedPaging(): PagingSource<Int, LightConversationEntity>

    @Query(VISIBLE_DIRECTORY + " ORDER BY is_pinned DESC, update_at DESC, id")
    fun observeDirectory(): Flow<List<LightConversationEntity>>

    @Query(DIRECTORY_QUERY)
    fun directoryPaging(
        folderId: String?,
        assistantId: String?,
        query: String,
        sortByCreateTime: Boolean,
    ): PagingSource<Int, LightConversationEntity>

    @Query("SELECT title FROM conversationentity WHERE assistant_id = :assistantId")
    suspend fun getTitlesOfAssistant(assistantId: String): List<String>

    @Query(
        "SELECT * FROM conversationentity WHERE data_scope_id = :assistantId AND assistant_id = data_scope_id ORDER BY is_pinned DESC, update_at DESC LIMIT :limit"
    )
    suspend fun getRecentConversationsOfAssistant(assistantId: String, limit: Int): List<ConversationEntity>

    @Query("SELECT * FROM conversationentity ORDER BY is_pinned DESC, update_at DESC LIMIT :limit")
    suspend fun getRecentConversations(limit: Int): List<ConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE id = :id")
    fun getConversationFlowById(id: String): Flow<ConversationEntity?>

    @Query("SELECT id FROM conversationentity")
    suspend fun getAllIds(): List<String>

    @Query("SELECT * FROM conversationentity WHERE id = :id")
    suspend fun getConversationById(id: String): ConversationEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM conversationentity WHERE id = :id)")
    suspend fun existsById(id: String): Boolean

    @Query(FOLDER_EXISTS_QUERY)
    suspend fun folderExists(folderId: String): Boolean

    @Query(LIVE_FOLDER_ID_QUERY)
    suspend fun liveFolderId(id: String): String?

    @Insert
    suspend fun insert(conversation: ConversationEntity)

    @Update
    suspend fun update(conversation: ConversationEntity): Int

    @Delete
    suspend fun delete(conversation: ConversationEntity)

    @Query("UPDATE conversationentity SET nodes = '[]' WHERE id = :id")
    suspend fun resetConversationNodes(id: String)

    @Query("DELETE FROM conversationentity WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM conversationentity")
    suspend fun deleteAll()

    @Query("UPDATE conversationentity SET is_pinned = :isPinned WHERE id = :id")
    suspend fun updatePinStatus(id: String, isPinned: Boolean): Int

    @Query(UPDATE_FOLDER_ID_QUERY)
    suspend fun updateFolderId(id: String, folderId: String): Int

    @Query("UPDATE conversationentity SET title = :title WHERE id = :id")
    suspend fun updateTitle(id: String, title: String): Int

    @Query("UPDATE conversationentity SET suggestions = :chatSuggestions WHERE id = :id")
    suspend fun updateChatSuggestions(id: String, chatSuggestions: String): Int

    @Query(
        """UPDATE conversationentity SET assistant_id = :assistantId, data_scope_id = :dataScopeId,
           original_config = COALESCE(original_config, :originalConfig), config = :config,
           custom_system_prompt = :customSystemPrompt, mode_injection_ids = :modeInjectionIds,
           lorebook_ids = :lorebookIds, workspace_cwd = :workspaceCwd WHERE id = :id"""
    )
    suspend fun updateConfig(
        assistantId: String,
        dataScopeId: String?,
        originalConfig: String?,
        id: String,
        config: String,
        customSystemPrompt: String,
        modeInjectionIds: String,
        lorebookIds: String,
        workspaceCwd: String,
    ): Int

    @Query("SELECT COUNT(*) FROM conversationentity")
    suspend fun countAll(): Int

    @Query("SELECT assistant_id AS assistantId, COUNT(*) AS count FROM conversationentity GROUP BY assistant_id")
    suspend fun countByAssistant(): List<AssistantConversationCount>

    @Query(
        "SELECT strftime('%Y-%m-%d', create_at/1000, 'unixepoch', 'localtime') AS day, " +
            "COUNT(*) AS count " +
            "FROM conversationentity " +
            "WHERE create_at >= :startMillis " +
            "GROUP BY day"
    )
    suspend fun getConversationCountPerDay(startMillis: Long): List<ConversationDayCount>
}

data class ConversationDayCount(val day: String, val count: Int)

data class AssistantConversationCount(val assistantId: String, val count: Int)
