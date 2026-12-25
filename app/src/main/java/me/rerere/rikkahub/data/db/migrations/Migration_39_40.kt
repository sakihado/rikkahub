package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.db.DatabaseMigrationTracker

/** Keep the original config verbatim before the first lazy binding. Never deserialize messages here. */
val Migration_39_40 = object : Migration(39, 40) {
    override fun migrate(db: SupportSQLiteDatabase) {
        DatabaseMigrationTracker.onMigrationStart(39, 40)
        try {
            db.execSQL("ALTER TABLE ConversationEntity ADD COLUMN data_scope_id TEXT")
            db.execSQL("ALTER TABLE ConversationEntity ADD COLUMN original_config TEXT")
            db.execSQL("UPDATE ConversationEntity SET original_config = config, data_scope_id = NULLIF(assistant_id, '')")
            db.execSQL("ALTER TABLE usage_record ADD COLUMN details TEXT")
        } finally {
            DatabaseMigrationTracker.onMigrationEnd()
        }
    }
}
