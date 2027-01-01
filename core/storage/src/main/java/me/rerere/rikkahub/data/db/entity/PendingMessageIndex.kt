package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey

/** One durable FTS repair request per conversation, coalesced across checkpoints. */
@Entity(
    tableName = "message_fts_pending",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class PendingMessageIndex(
    @PrimaryKey @ColumnInfo(name = "conversation_id") val conversationId: String,
)
