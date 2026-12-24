package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.db.DatabaseMigrationTracker

/** Private folders cannot become shared environments. Keep every conversation and its original preset. */
val Migration_38_39 = object : Migration(38, 39) {
    override fun migrate(db: SupportSQLiteDatabase) {
        DatabaseMigrationTracker.onMigrationStart(38, 39)
        try {
            db.execSQL("UPDATE ConversationEntity SET folder_id = '' WHERE folder_id != ''")
            db.execSQL("DROP TABLE conversation_folder")
            db.execSQL(
                """CREATE TABLE conversation_folder (
                    id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL,
                    sort_index INTEGER NOT NULL DEFAULT 0, create_at INTEGER NOT NULL,
                    workspace_id TEXT, default_assistant_id TEXT, system_prompt TEXT
                )"""
            )
        } finally {
            DatabaseMigrationTracker.onMigrationEnd()
        }
    }
}
