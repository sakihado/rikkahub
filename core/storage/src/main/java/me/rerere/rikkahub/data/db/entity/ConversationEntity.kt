package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey

@Entity
data class ConversationEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("assistant_id", defaultValue = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
    val assistantId: String,
    @ColumnInfo("title")
    val title: String,
    @ColumnInfo("nodes")
    val nodes: String,
    @ColumnInfo("create_at")
    val createAt: Long,
    @ColumnInfo("update_at")
    val updateAt: Long,
    @ColumnInfo("suggestions", defaultValue = "[]")
    val chatSuggestions: String,
    @ColumnInfo("is_pinned", defaultValue = "0")
    val isPinned: Boolean,
    @ColumnInfo("custom_system_prompt", defaultValue = "")
    val customSystemPrompt: String = "",
    @ColumnInfo("mode_injection_ids", defaultValue = "[]")
    val modeInjectionIds: String = "[]",
    @ColumnInfo("lorebook_ids", defaultValue = "[]")
    val lorebookIds: String = "[]",
    @ColumnInfo("workspace_cwd", defaultValue = "")
    val workspaceCwd: String = "",
    @ColumnInfo("folder_id", defaultValue = "")
    val folderId: String = "",
    @ColumnInfo("config", defaultValue = "")
    val config: String = "",
    @ColumnInfo("context_state", defaultValue = "")
    val contextState: String = "",
    // 最后一条消息的摘要，保存会话时从消息里算出来，会话列表直接读它，不用加载消息
    @ColumnInfo("preview", defaultValue = "")
    val preview: String = "",
    @ColumnInfo("data_scope_id")
    val dataScopeId: String? = null,
    @ColumnInfo("original_config")
    val originalConfig: String? = null,
)

// Directory membership is independent of full header updates from a live conversation.
@Entity(
    tableName = "conversation_archive",
    foreignKeys = [ForeignKey(
        entity = ConversationEntity::class,
        parentColumns = ["id"],
        childColumns = ["conversation_id"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class ConversationArchiveEntity(
    @PrimaryKey @ColumnInfo("conversation_id") val conversationId: String,
    @ColumnInfo("archived_at") val archivedAt: Long,
)

/** Confirmed personal input only. Sequence is allocated by SQLite, never a clock or bubble index. */
@Entity(
    tableName = "conversation_queue",
    foreignKeys = [ForeignKey(
        entity = ConversationEntity::class, parentColumns = ["id"], childColumns = ["conversation_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [androidx.room.Index(value = ["conversation_id", "item_id"], unique = true)],
)
data class QueuedInputEntity(
    @PrimaryKey(autoGenerate = true) val sequence: Long = 0,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "item_id") val itemId: String,
    val payload: String,
)
