package me.rerere.rikkahub.data.db.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration_36_37_Test {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        RequerySQLiteOpenHelperFactory(),
    )

    @Test
    fun pendingIndexTableStartsEmptyAndPreservesLegacyRows() {
        val name = "migration-36-37-test"
        helper.createDatabase(name, 36).use { db ->
            db.execSQL(
                "INSERT INTO ConversationEntity (id, assistant_id, title, nodes, create_at, update_at) " +
                    "VALUES ('c', 'a', 'legacy', '[]', 1, 2)"
            )
            db.execSQL("INSERT INTO message_node VALUES ('n', 'c', 0, '[{},{}]', 1)")
            db.execSQL("CREATE TABLE message_fts_rowid(fts_rowid INTEGER PRIMARY KEY, conversation_id TEXT NOT NULL)")
            db.execSQL("INSERT INTO message_fts_rowid VALUES (7, 'c')")
        }
        // FTS side tables are owned by the onOpen callback, not Room's schema validator.
        helper.runMigrationsAndValidate(name, 37, false).use { db ->
            db.query("SELECT * FROM message_fts_pending").use { assertEquals(0, it.count) }
            db.query(
                "SELECT title, messages, select_index, fts_rowid FROM ConversationEntity c " +
                    "JOIN message_node n ON n.conversation_id=c.id JOIN message_fts_rowid f ON f.conversation_id=c.id"
            ).use {
                assertTrue(it.moveToFirst())
                assertEquals("legacy", it.getString(0))
                assertEquals("[{},{}]", it.getString(1))
                assertEquals(1, it.getInt(2))
                assertEquals(7, it.getInt(3))
            }
        }
    }
}
