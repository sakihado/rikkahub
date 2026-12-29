package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.bodySource
import me.rerere.rikkahub.data.model.originalRows
import me.rerere.rikkahub.data.model.storedFileUrls
import me.rerere.rikkahub.data.ai.history.HistoryEvidence
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import kotlin.uuid.Uuid
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.sync.DatabaseBackup
import me.rerere.rikkahub.service.CHAT_DRAFTS_FILE
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.util.HexFormat
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile

class FrozenHistoryTest {
    private val fixtures = File("src/test/resources/history-v1")
    private val manifest = JsonInstant.parseToJsonElement(fixtures.resolve("manifest.json").readText()).jsonObject
    private val source = fixtures.resolve("source.sqlite.gz").inputStream().use { stream ->
        GZIPInputStream(stream).use { it.readBytes() }
    }

    private fun ByteArray.digest() = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(this))

    private suspend fun <T> copyOf(bytes: ByteArray, block: suspend Connection.() -> T): T {
        val copy = File.createTempFile("history-v1", ".sqlite")
        try {
            copy.writeBytes(bytes)
            return DriverManager.getConnection("jdbc:sqlite:${copy.absolutePath}").use { it.block() }
        } finally {
            copy.delete()
        }
    }

    private fun Connection.rawNodes() = rows(
        "SELECT id, conversation_id, node_index, messages, select_index FROM message_node ORDER BY conversation_id, node_index"
    ).map { MessageNodeEntity(it[0], it[1], it[2].toInt(), it[3], it[4].toInt()) }

    private suspend fun Connection.verify() = rawNodes().also { raw ->
        assertEquals("41", rows("PRAGMA user_version").single().single())
        assertTrue(rows("PRAGMA foreign_key_check").isEmpty())
        for ((table, count) in manifest.getValue("rows").jsonObject) {
            assertEquals(table, count.jsonPrimitive.content, rows("SELECT COUNT(*) FROM `$table`").single().single())
        }
        val nodes = readLegacyNodes(forIndex = true) { limit, offset -> raw.drop(offset).take(limit) }
        assertEquals(raw.size, nodes.size)
        val expected = manifest.getValue("nodes").jsonArray
        assertEquals(expected.size, nodes.size)
        nodes.forEachIndexed { index, node ->
            val row = expected[index].jsonObject
            assertEquals(row.getValue("id").jsonPrimitive.content, node.id.toString())
            assertEquals(row.getValue("select_index").jsonPrimitive.int, node.selectIndex)
            val candidates = row.getValue("candidates").jsonArray
            assertEquals(candidates.map { it.jsonObject.getValue("id").jsonPrimitive.content }, node.messages.map { it.id.toString() })
            node.messages.forEachIndexed { i, message ->
                val body = candidates[i].jsonObject.getValue("text").jsonArray.joinToString("\n") { it.jsonPrimitive.content }
                assertEquals(body, message.toText())
            }
        }
        val calls = nodes.flatMap { it.messages }.flatMap { it.getTools() }
        assertEquals(1, calls.count { it.outcomeUnknown })
        assertEquals(1, calls.count { it.isPending })
        assertEquals(listOf("""{"continue":"否"}""", """{"mode":"原文"}"""),
            calls.mapNotNull { (it.approvalState as? ToolApprovalState.Answered)?.answer })
    }

    @Test fun `frozen source and paired backup match the pre-v2 inventory`() = runTest {
        assertEquals(manifest.getValue("sourceSHA256").jsonPrimitive.content, source.digest())
        val original = copyOf(source) { verify() }
        ZipFile(fixtures.resolve("backup.zip")).use { zip ->
            val entries = manifest.getValue("backupEntries").jsonObject
            assertEquals(entries.size, zip.size())
            fun bytes(name: String) = zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
            for ((name, digest) in entries) assertEquals(name, digest.jsonPrimitive.content, bytes(name).digest())
            val drafts = JsonInstant.parseToJsonElement(bytes(CHAT_DRAFTS_FILE).decodeToString()).jsonObject
            assertEquals(manifest.getValue("drafts"), drafts.getValue("drafts"))
            assertEquals(original, copyOf(bytes(DatabaseBackup.ARCHIVE_DATABASE)) { verify() })
        }
    }

    @Test fun migratedDesignPreservesBothAlternativesButOnlyProjectsAuthorizedMaterial() = runTest {
        HistoryDatabase().use { database ->
            database.migrateFrozen()
            val chat = database.reopen(Uuid.parse("a32405f8-c819-4b0b-9a1c-1139d8f482c1"))
            assertEquals(listOf(0, 0, 1), chat.messageNodes.map { it.selectIndex })
            assertEquals(listOf("备选正文", "选中正文"), chat.messageNodes.last().messages.map { it.toText() })
            assertEquals(setOf("spec.txt", "other.txt"), chat.storedFileUrls().map { it.substringAfterLast('/') }.toSet())
            val input = chat.messageNodes[1].candidates!!.single().originalRows().single()
            assertEquals(input.bodySource(), chat.contextState.pins.single())
            assertEquals("只保留原文", chat.contextState.agreements.single().text)
            val history = ContextHistory(chat)
            val outgoing = ContextProjection(history).render()
            val text = outgoing.joinToString { it.toText() }
            for (word in listOf("请保留这项约定。\n正文 ✅", "选中正文", "保留哪个", "原文")) assertTrue(text, word in text)
            for (word in listOf("前缀", "这段必须排除", "备选正文", "后台完成")) assertTrue(text, word !in text)
            assertTrue(outgoing.all { it.getTools().isEmpty() })
            val receipt = HistoryEvidence(history.modelBranch.last(), 0)
            assertEquals("dc48794b-8fbb-46bd-970b-73a5462c8fdd", receipt.archive?.archiveId)
            assertEquals("offline", chat.currentMessages.last().executionSegments.single().source.providerName)
            assertEquals("1", database.connection.rows("SELECT COUNT(*) FROM usage_record").single().single())
            assertEquals("6", database.connection.rows("SELECT COUNT(*) FROM history_original").single().single())
            assertEquals(chat.messageNodes, database.reopen(chat.id).messageNodes)
        }
    }

    @Test fun oldReadbackIsNotASecondSourceAfterExclusion() = runTest {
        HistoryDatabase().use { db ->
            db.migrateFrozen("""UPDATE message_node SET messages = json_set(messages,
                '$[1].parts[0].toolName','conversation_history', '$[1].parts[0].output[0].text','这段必须排除')
                WHERE id = '7e2d2957-fedb-4af1-abd4-d8136dfd7694'""")
            val chat = db.reopen(Uuid.parse("a32405f8-c819-4b0b-9a1c-1139d8f482c1"))
            val history = ContextHistory(chat)
            val reader = ConversationHistoryReader(db.archives, chat.id) { history.modelBranch }
            assertTrue(reader.search("这段必须排除").hits.isEmpty())
            assertTrue(reader.search("保留哪个").hits.isNotEmpty())
            assertTrue(ContextProjection(history).render().none { "这段必须排除" in it.toText() })
        }
    }

    @Test fun migrationRebindsOnlyLiveContextCoordinates() = runTest {
        HistoryDatabase().use { db ->
            val id = Uuid.parse("a32405f8-c819-4b0b-9a1c-1139d8f482c1")
            val deleted = Uuid.random()
            db.migrateFrozen("""UPDATE ConversationEntity SET context_state = json_insert(context_state,
                '$.excludedMessages[#]', '$deleted',
                '$.pins[#]', json_set(json_extract(context_state, '$.pins[0]'), '$.messageId', '$deleted'),
                '$.pins[#]', json_set(json_extract(context_state, '$.pins[0]'), '$.index', 99),
                '$.pins[#]', json_set(json_extract(context_state, '$.pins[0]'), '$.index', 0, '$.version', 'stale'),
                '$.omitted', json_array(json_object('source', json_object('messageId', '$deleted',
                    'index', 1, 'version', 'gone'), 'bytes', 30))) WHERE id = '$id'""")
            val chat = db.reopen(id)
            assertEquals(setOf(chat.messageNodes.first().selectedId), chat.contextState.excludedMessages)
            val question = chat.messageNodes[1].candidates!!.single().originalRows().single()
            assertEquals(setOf(question.bodySource()), chat.contextState.pins)
            assertTrue(chat.contextState.omitted.isEmpty())
            assertTrue(ContextProjection(ContextHistory(chat)).render().none { "这段必须排除" in it.toText() })
        }
    }

    @Test fun corruptNodeOrUnreadableContextAbortsMigrationWithoutPartialDirectory() = runTest {
        for (sql in listOf(fixtures.resolve("broken-row.sql").readText(),
            "UPDATE ConversationEntity SET context_state = 'invalid' WHERE title = '施工'")) {
            HistoryDatabase().use { database ->
                assertTrue(runCatching { database.migrateFrozen(sql) }.isFailure)
                assertTrue(database.connection.rows("SELECT name FROM sqlite_master WHERE name='history_original'").isEmpty())
                assertTrue(database.connection.rawNodes().all { it.messages.startsWith("[{" ) })
            }
        }
    }

    @Test fun `raw totals catch the row that normal loading omits`() = runTest {
        copyOf(source) {
            createStatement().use { it.execute(fixtures.resolve("broken-row.sql").readText()) }
            val raw = rawNodes()
            var skipped = 0
            val loaded = readLegacyNodes(false, onSkipped = { skipped++ }) { limit, offset -> raw.drop(offset).take(limit) }
            assertEquals(6, raw.size)
            assertEquals(5, loaded.size)
            assertEquals(1, skipped)
            assertEquals(raw, rawNodes())
        }
    }
}
