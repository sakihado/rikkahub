package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ProjectEntity

internal const val UNFILE_CONVERSATIONS_QUERY =
    "UPDATE ConversationEntity SET folder_id = '' WHERE folder_id = :id"
internal const val DELETE_FOLDER_QUERY =
    "DELETE FROM conversation_folder WHERE id = :id"

@Dao
interface ProjectDAO {
    @Query("SELECT * FROM conversation_folder ORDER BY sort_index, create_at, id")
    fun observeAll(): Flow<List<ProjectEntity>>

    @Query("SELECT * FROM conversation_folder WHERE id = :id")
    suspend fun getById(id: String): ProjectEntity?

    @Insert
    suspend fun insert(project: ProjectEntity)

    @Query("UPDATE conversation_folder SET name = :name WHERE id = :id")
    suspend fun rename(id: String, name: String): Int

    @Query(UNFILE_CONVERSATIONS_QUERY)
    suspend fun unfileConversations(id: String)

    @Query(DELETE_FOLDER_QUERY)
    suspend fun deleteById(id: String)

    @Transaction
    suspend fun delete(id: String) {
        unfileConversations(id)
        deleteById(id)
    }
}
