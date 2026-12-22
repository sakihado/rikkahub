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
class Migration_37_38_Test {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        RequerySQLiteOpenHelperFactory(),
    )

    @Test
    fun dropsOnlyLegacyGalleryAcrossBothUpgrades() {
        val name = "migration-36-37-38-test"
        val branches = """[{"id":"a"},{"id":"b"}]"""
        helper.createDatabase(name, 36).use { db ->
            db.execSQL(
                "INSERT INTO ConversationEntity (id, assistant_id, title, nodes, create_at, update_at) " +
                    "VALUES ('c', 'assistant', 'legacy', '[]', 1, 2)"
            )
            db.execSQL("INSERT INTO message_node VALUES ('n', 'c', 0, ?, 1)", arrayOf<Any?>(branches))
            db.execSQL(
                "INSERT INTO GenMediaEntity (path, model_id, prompt, create_at) " +
                    "VALUES ('legacy.png', 'm', 'old', 1)"
            )
            db.execSQL("INSERT INTO media_creation_session VALUES ('s', 'keep', '{}', 1, 2)")
            db.execSQL("INSERT INTO media_creation_node VALUES ('mn', 's', 'r', 1)")
            db.execSQL(
                "INSERT INTO media_creation_record (id, session_id, node_id, provider_id, provider_name, " +
                    "model_id, kind, prompt, params, inputs, status, outputs, create_at, update_at) " +
                    "VALUES ('r', 's', 'mn', 'p', 'provider', 'm', 'image', 'keep me', '{}', '[]', 'done', '[]', 1, 2)"
            )
        }
        helper.runMigrationsAndValidate(name, 37, true).use { db ->
            db.query("SELECT path FROM GenMediaEntity").use { assertEquals(1, it.count) }
            db.query("SELECT * FROM message_fts_pending").use { assertEquals(0, it.count) }
            db.execSQL("INSERT INTO message_fts_pending VALUES ('c')")
        }
        helper.runMigrationsAndValidate(name, 38, true).use { db ->
            db.query("SELECT name FROM sqlite_master WHERE name = 'GenMediaEntity'").use { assertEquals(0, it.count) }
            db.query(
                "SELECT c.title, n.messages, n.select_index FROM ConversationEntity c " +
                    "JOIN message_node n ON n.conversation_id = c.id " +
                    "JOIN message_fts_pending f ON f.conversation_id = c.id WHERE c.id = 'c'"
            ).use {
                assertEquals(1, it.count)
                assertTrue(it.moveToFirst())
                assertEquals("legacy", it.getString(0))
                assertEquals(branches, it.getString(1))
                assertEquals(1, it.getInt(2))
            }
            db.query(
                "SELECT r.prompt FROM media_creation_session s JOIN media_creation_node n ON n.session_id = s.id " +
                    "JOIN media_creation_record r ON r.node_id = n.id AND r.id = n.selected_record_id WHERE s.id = 's'"
            ).use {
                assertEquals(1, it.count)
                assertTrue(it.moveToFirst())
                assertEquals("keep me", it.getString(0))
            }
            db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
        }
    }
}
