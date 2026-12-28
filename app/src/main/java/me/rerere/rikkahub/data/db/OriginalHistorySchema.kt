package me.rerere.rikkahub.data.db

import androidx.sqlite.db.SupportSQLiteDatabase

/** Both the daily database and a staged restore use this gate. Never read an isolated directory as v1. */
internal fun SupportSQLiteDatabase.checkPublishedHistoryFormat() {
    val isolated = query(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name IN ('history_candidate', 'history_original') LIMIT 1"
    ).use { it.moveToFirst() }
    check(!isolated) { "Unreleased message history format" }
}

/** H01: explicit installation in empty, isolated fixtures only. Not a Room migration or an onOpen hook.
 * A v1 node may never be interpreted as a directory of candidate IDs (or vice versa). */
internal fun SupportSQLiteDatabase.createOriginalHistoryTables() {
    check(inTransaction())
    check(!query("SELECT 1 FROM ConversationEntity LIMIT 1").use { it.moveToFirst() })
    execSQL("CREATE UNIQUE INDEX history_node_owner ON message_node(conversation_id, id)")
    execSQL(
        """CREATE TABLE history_candidate (
            conversation_id TEXT NOT NULL, id TEXT NOT NULL, node_id TEXT NOT NULL, question_id TEXT,
            pending TEXT NOT NULL,
            original_count INTEGER NOT NULL CHECK(original_count >= 0),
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
            UNIQUE(conversation_id, id),
            FOREIGN KEY(conversation_id, candidate_id) REFERENCES history_candidate(conversation_id, id) ON DELETE CASCADE
        )"""
    )
}
