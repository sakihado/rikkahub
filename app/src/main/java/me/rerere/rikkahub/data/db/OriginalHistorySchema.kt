package me.rerere.rikkahub.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import androidx.sqlite.db.SupportSQLiteDatabase

internal fun SupportSQLiteDatabase.createOriginalHistoryTables() {
    check(inTransaction())
    execSQL("CREATE UNIQUE INDEX history_node_owner ON message_node(conversation_id, id)")
    execSQL(
        """CREATE TABLE history_candidate (
            conversation_id TEXT NOT NULL, id TEXT NOT NULL, node_id TEXT NOT NULL, question_id TEXT,
            pending TEXT NOT NULL,
            original_count INTEGER NOT NULL,
            PRIMARY KEY(conversation_id, id),
            FOREIGN KEY(conversation_id, node_id) REFERENCES message_node(conversation_id, id) ON DELETE CASCADE
        )"""
    )
    execSQL("CREATE INDEX history_node_candidates ON history_candidate(conversation_id, node_id)")
    execSQL(
        """CREATE TABLE history_original (
            conversation_id TEXT NOT NULL, candidate_id TEXT NOT NULL, position INTEGER NOT NULL,
            id TEXT NOT NULL, version TEXT NOT NULL, payload TEXT NOT NULL,
            PRIMARY KEY(conversation_id, candidate_id, position),
            FOREIGN KEY(conversation_id, candidate_id) REFERENCES history_candidate(conversation_id, id) ON DELETE CASCADE
        )"""
    )
    execSQL("CREATE UNIQUE INDEX history_identity ON history_original(conversation_id, id)")
}

@Entity(
    tableName = "history_candidate",
    primaryKeys = ["conversation_id", "id"],
    foreignKeys = [ForeignKey(
        entity = MessageNodeEntity::class, parentColumns = ["conversation_id", "id"],
        childColumns = ["conversation_id", "node_id"], onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("conversation_id", "node_id", name = "history_node_candidates")],
)
internal data class HistoryCandidateEntity(
    val conversation_id: String, val id: String, val node_id: String, val question_id: String?,
    val pending: String, val original_count: Int,
)

@Entity(
    tableName = "history_original",
    primaryKeys = ["conversation_id", "candidate_id", "position"],
    foreignKeys = [ForeignKey(
        entity = HistoryCandidateEntity::class, parentColumns = ["conversation_id", "id"],
        childColumns = ["conversation_id", "candidate_id"], onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("conversation_id", "id", unique = true, name = "history_identity")],
)
internal data class HistoryOriginalEntity(
    val conversation_id: String, val candidate_id: String, val position: Int,
    val id: String, val version: String, val payload: String,
)
