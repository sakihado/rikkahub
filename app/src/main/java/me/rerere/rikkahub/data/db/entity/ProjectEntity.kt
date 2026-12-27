package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/** Folder rows keep legacy project columns intact for compatibility; never clear them on rename. */
@Entity(tableName = "conversation_folder")
data class ProjectEntity(
    @PrimaryKey val id: String,
    val name: String,
    @ColumnInfo("sort_index", defaultValue = "0") val sortIndex: Int = 0,
    @ColumnInfo("create_at") val createAt: Long,
    @ColumnInfo("workspace_id") val workspaceId: String? = null,
    @ColumnInfo("default_assistant_id") val defaultAssistantId: String? = null,
    @ColumnInfo("system_prompt") val systemPrompt: String? = null,
)
