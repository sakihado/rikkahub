package me.rerere.rikkahub.data.db.migrations

import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.dao.ARCHIVED_DIRECTORY
import me.rerere.rikkahub.data.db.dao.ARCHIVE_CONVERSATION
import me.rerere.rikkahub.data.db.dao.DIRECTORY_QUERY
import me.rerere.rikkahub.data.db.dao.RESTORE_CONVERSATION
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.ConversationFilter
import me.rerere.rikkahub.data.model.ProjectScope
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import kotlin.uuid.Uuid

class Migration_38_39_Test {
    private fun Connection.installSchema(version: Int) {
        val schema = File("schemas/me.rerere.rikkahub.data.db.AppDatabase/$version.json")
        val db = JsonInstant.parseToJsonElement(schema.readText()).jsonObject.getValue("database").jsonObject
        createStatement().use { statement ->
            statement.execute("PRAGMA foreign_keys = ON")
            for (entity in db.getValue("entities").jsonArray) {
                val table = entity.jsonObject.getValue("tableName").jsonPrimitive.content
                for (part in listOf(entity) + entity.jsonObject["indices"]?.jsonArray.orEmpty()) {
                    val sql = part.jsonObject.getValue("createSql").jsonPrimitive.content
                    statement.execute(sql.replace("\${TABLE_NAME}", table))
                }
            }
            statement.execute("PRAGMA user_version = $version")
        }
    }

    // Only bridge Room's Android execSQL to JDBC. Execute the actual migration against SQLite.
    private fun Connection.migrate(migration: androidx.room.migration.Migration = Migration_38_39) {
        val db = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader, arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            check(method.name == "execSQL")
            createStatement().use { it.execute(args.single() as String) }
            null
        } as SupportSQLiteDatabase
        assertEquals(migration.startVersion.toString(), rows("PRAGMA user_version").single().single())
        autoCommit = false
        migration.migrate(db)
        createStatement().use { it.execute("PRAGMA user_version = ${migration.endVersion}") }
        commit()
        autoCommit = true
    }

    private fun Connection.rows(sql: String) = createStatement().use { statement ->
        statement.executeQuery(sql).use { cursor ->
            buildList {
                while (cursor.next()) add((1..cursor.metaData.columnCount).map { cursor.getString(it) })
            }
        }
    }

    private fun Connection.directory(filter: ConversationFilter, query: String = "", byCreation: Boolean = false) =
        prepareStatement(DIRECTORY_QUERY).use { statement ->
            statement.setString(1, filter.folderKey)
            statement.setString(2, filter.assistantId?.toString())
            statement.setString(3, query)
            statement.setBoolean(4, byCreation)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString("id")) } }
        }

    @Test
    fun `38 keeps all rows and branch payloads then permits mixed presets in one project`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.installSchema(38)
            val ids = List(3) { Uuid.random().toString() }
            val assistants = List(2) { Uuid.random() }
            val workspaces = List(2) { Uuid.random() }
            val folders = List(2) { Uuid.random() }
            db.createStatement().use { sql ->
                repeat(2) { i ->
                    sql.execute("INSERT INTO workspaces(id,name,root,shell_status,created_at,updated_at) " +
                        "VALUES('${workspaces[i]}','space$i','root$i','READY',1,2)")
                    sql.execute("INSERT INTO conversation_folder VALUES('${folders[i]}','${assistants[i]}','old$i',0,1)")
                }
                ids.forEachIndexed { i, id ->
                    val config = JsonInstant.encodeToString(ConversationConfig(workspaceId = workspaces[i % 2]))
                    val folder = folders.getOrNull(i)?.toString().orEmpty()
                    sql.execute("INSERT INTO ConversationEntity " +
                        "(id,assistant_id,title,nodes,create_at,update_at,folder_id,config,workspace_cwd,context_state) " +
                        "VALUES('$id','${assistants[i % 2]}','chat$i','[]',1,$i,'$folder','$config','/workspace/$i','{}')")
                    val messages = listOf(UIMessage.assistant("branch $i"), UIMessage.assistant("正文 $i"))
                    val payload = JsonInstant.encodeToString(messages)
                    sql.execute("INSERT INTO message_node VALUES('${Uuid.random()}','$id',0,'$payload',1)")
                }
            }
            val history = "SELECT id, assistant_id, title, nodes, config, workspace_cwd, context_state, " +
                "create_at, update_at, is_pinned, suggestions, custom_system_prompt, mode_injection_ids, " +
                "lorebook_ids, preview FROM ConversationEntity ORDER BY title"
            val before = db.rows(history)
            val nodes = db.rows("SELECT * FROM message_node ORDER BY id")
            val roots = db.rows("SELECT * FROM workspaces ORDER BY id")
            db.migrate()
            assertEquals(before, db.rows(history))
            assertEquals(nodes, db.rows("SELECT * FROM message_node ORDER BY id"))
            assertEquals(roots, db.rows("SELECT * FROM workspaces ORDER BY id"))
            db.rows(history).forEachIndexed { i, row ->
                assertEquals(assistants[i % 2].toString(), row[1])
                assertEquals(workspaces[i % 2], JsonInstant.decodeFromString<ConversationConfig>(row[4]).workspaceId)
                assertEquals("/workspace/$i", row[5])
            }
            assertTrue(db.rows("PRAGMA foreign_key_check").isEmpty())
            assertTrue(db.rows("SELECT * FROM conversation_folder").isEmpty())
            DriverManager.getConnection("jdbc:sqlite::memory:").use { fresh ->
                fresh.installSchema(39)
                for (pragma in listOf("table_info", "index_list", "foreign_key_list")) {
                    val query = "PRAGMA $pragma(conversation_folder)"
                    assertEquals(fresh.rows(query), db.rows(query))
                }
            }
            val unfiled = ConversationFilter(ProjectScope.Unfiled)
            assertTrue(db.rows("SELECT id FROM ConversationEntity WHERE folder_id != ''").isEmpty())
            val project = Uuid.random()
            db.createStatement().use { sql ->
                sql.execute("INSERT INTO conversation_folder(id,name,create_at,workspace_id,default_assistant_id,system_prompt) " +
                    "VALUES('$project','Mixed',1,'${workspaces.first()}','${assistants.first()}','project')")
                sql.execute("UPDATE ConversationEntity SET folder_id = '$project' WHERE update_at < 2")
            }
            assertEquals(before, db.rows(history))
            val snapshot = File.createTempFile("pre40", ".db")
            try {
                snapshot.delete()
                db.createStatement().use { it.execute("VACUUM INTO '${snapshot.absolutePath}'") }
                DriverManager.getConnection("jdbc:sqlite:${snapshot.absolutePath}").use { restored ->
                    restored.migrate(Migration_39_40)
                    assertEquals(before, restored.rows(history))
                    assertEquals(nodes, restored.rows("SELECT * FROM message_node ORDER BY id"))
                    assertEquals(roots, restored.rows("SELECT * FROM workspaces ORDER BY id"))
                    assertTrue(restored.rows("SELECT id FROM ConversationEntity WHERE data_scope_id IS NOT assistant_id OR original_config IS NOT config").isEmpty())
                    restored.createStatement().use { it.execute("UPDATE ConversationEntity SET data_scope_id=NULL, assistant_id='other', config='{}'") }
                    assertTrue(restored.rows("SELECT id FROM ConversationEntity WHERE data_scope_id=assistant_id").isEmpty())
                    assertEquals(before.map { it[4] }, restored.rows("SELECT original_config FROM ConversationEntity ORDER BY title").map { it.single() })
                    DriverManager.getConnection("jdbc:sqlite::memory:").use { fresh ->
                        fresh.installSchema(40)
                        for (table in listOf("ConversationEntity", "usage_record")) {
                            val query = "PRAGMA table_info($table)"
                            assertEquals(fresh.rows(query), restored.rows(query))
                        }
                    }
                }
                // Exercise today's actual directory query after upgrading the mixed-project fixture.
                db.migrate(Migration_39_40)
                db.migrate(Migration_40_41)
                val filter = ConversationFilter(ProjectScope.InProject(project))
                assertEquals(ids.reversed(), db.directory(ConversationFilter()))
                assertEquals(listOf(ids[2]), db.directory(unfiled))
                assertEquals(listOf(ids[1], ids[0]), db.directory(filter))
                assertEquals(listOf(ids[1]), db.directory(filter.copy(assistantId = assistants[1])))
                assertEquals(listOf(ids[0]), db.directory(filter, "chat0"))
                // Renaming a legacy folder only updates name; deleting it unfiles chats without changing their config.
                db.createStatement().use { sql ->
                    sql.execute("UPDATE conversation_folder SET name = 'Renamed' WHERE id = '$project'")
                }
                assertEquals(
                    listOf(listOf("Renamed", workspaces.first().toString(), assistants.first().toString(), "project")),
                    db.rows("SELECT name, workspace_id, default_assistant_id, system_prompt FROM conversation_folder WHERE id = '$project'"),
                )
                db.createStatement().use { sql ->
                    sql.execute("UPDATE ConversationEntity SET folder_id = '' WHERE folder_id = '$project'")
                    sql.execute("DELETE FROM conversation_folder WHERE id = '$project'")
                }
                assertEquals(before, db.rows(history))
                assertTrue(db.rows("SELECT id FROM ConversationEntity WHERE folder_id != ''").isEmpty())
            } finally {
                snapshot.delete()
            }
        }
    }

    @Test
    fun `archive survives reopen and header writes without moving or rewriting a pinned conversation`() {
        val file = File.createTempFile("archive", ".db")
        val url = "jdbc:sqlite:${file.absolutePath}"
        val project = Uuid.random()
        val assistant = Uuid.random()
        val all = ConversationFilter()
        val filters = listOf(all, ConversationFilter(ProjectScope.InProject(project)), all.copy(assistantId = assistant))
        val history = "SELECT * FROM ConversationEntity ORDER BY id"
        val nodes = "SELECT * FROM message_node"
        val candidates = listOf(
            UIMessage.user("first branch"),
            UIMessage.user("").copy(parts = listOf(UIMessagePart.Image("file:///chat/photo.jpg"))),
        )
        try {
            DriverManager.getConnection(url).use { db ->
                db.installSchema(40)
                db.createStatement().use { sql ->
                    sql.execute("INSERT INTO ConversationEntity " +
                        "(id, assistant_id, title, nodes, create_at, update_at, is_pinned, folder_id) VALUES " +
                        "('a','$assistant','pinned','[]',1,2,1,'$project'),('b','$assistant','other','[]',3,4,0,'$project')")
                    val payload = JsonInstant.encodeToString(candidates)
                    sql.execute("INSERT INTO message_node VALUES('node','a',0,'$payload',1)")
                }
                val headers = db.rows(history)
                val branches = db.rows(nodes)
                db.migrate(Migration_40_41)
                DriverManager.getConnection("jdbc:sqlite::memory:").use { fresh ->
                    fresh.installSchema(41)
                    for (pragma in listOf("table_info", "index_list", "foreign_key_list")) {
                        val query = "PRAGMA $pragma(conversation_archive)"
                        assertEquals(fresh.rows(query), db.rows(query))
                    }
                }
                assertEquals(listOf("a", "b"), db.directory(all))
                assertTrue(db.rows(ARCHIVED_DIRECTORY).isEmpty())
                db.prepareStatement(ARCHIVE_CONVERSATION).use { insert ->
                    insert.setString(1, "a")
                    insert.setLong(2, 100)
                    insert.executeUpdate()
                    insert.executeUpdate()
                }
                assertEquals(headers, db.rows(history))
                assertEquals(branches, db.rows(nodes))
                db.createStatement().use { it.execute("UPDATE ConversationEntity SET title='edited', update_at=5 WHERE id='a'") }
            }
            DriverManager.getConnection(url).use { db ->
                db.createStatement().use { it.execute("PRAGMA foreign_keys = ON") }
                for (filter in filters) {
                    assertEquals(listOf("b"), db.directory(filter))
                    assertEquals(listOf("b"), db.directory(filter, byCreation = true))
                    assertTrue(db.directory(filter, "edited").isEmpty())
                }
                assertEquals(listOf("a"), db.rows(ARCHIVED_DIRECTORY).map { it.first() })
                val headers = db.rows(history)
                val branches = db.rows(nodes)
                db.prepareStatement(RESTORE_CONVERSATION).use {
                    it.setString(1, "a")
                    it.executeUpdate()
                }
                assertEquals(headers, db.rows(history))
                assertEquals(branches, db.rows(nodes))
                val restored = db.rows("SELECT messages, select_index FROM message_node").single()
                assertEquals(candidates, JsonInstant.decodeFromString<List<UIMessage>>(restored.first()))
                assertEquals("1", restored.last())
                filters.forEach { assertEquals(listOf("a", "b"), db.directory(it)) }
                assertTrue(db.rows(ARCHIVED_DIRECTORY).isEmpty())
                db.createStatement().use { sql ->
                    sql.execute("INSERT INTO conversation_archive VALUES('a', 100), ('b', 200)")
                    assertEquals(listOf("b", "a"), db.rows(ARCHIVED_DIRECTORY).map { it.first() })
                    sql.execute("DELETE FROM ConversationEntity WHERE id = 'a'")
                }
                assertEquals(listOf(listOf("b")), db.rows("SELECT conversation_id FROM conversation_archive"))
                assertTrue(db.rows(nodes).isEmpty())
                assertTrue(db.rows("PRAGMA foreign_key_check").isEmpty())
            }
        } finally {
            file.delete()
        }
    }
}
