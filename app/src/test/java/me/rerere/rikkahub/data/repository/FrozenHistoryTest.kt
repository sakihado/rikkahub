package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.test.runTest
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
        val nodes = readConversationNodes(forIndex = true) { limit, offset -> raw.drop(offset).take(limit) }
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

    @Test fun `raw totals catch the row that normal loading omits`() = runTest {
        copyOf(source) {
            createStatement().use { it.execute(fixtures.resolve("broken-row.sql").readText()) }
            val raw = rawNodes()
            var skipped = 0
            val loaded = readConversationNodes(false, onSkipped = { skipped++ }) { limit, offset -> raw.drop(offset).take(limit) }
            assertEquals(6, raw.size)
            assertEquals(5, loaded.size)
            assertEquals(1, skipped)
            assertEquals(raw, rawNodes())
        }
    }
}
