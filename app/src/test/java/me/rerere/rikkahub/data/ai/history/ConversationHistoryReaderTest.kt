package me.rerere.rikkahub.data.ai.history

import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryTool
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConversationHistoryReaderTest {
    @get:Rule val temp = TemporaryFolder()
    private val id = Uuid.random()
    private val store by lazy { ToolOutputStore.inDirectory(temp.root) }
    private val args = """{"path":"/workspace/logs/build.txt"}"""
    private var selected = emptyList<UIMessage>()
    private val reader by lazy { ConversationHistoryReader(store, id) { selected } }

    @Test
    fun `page through every occurrence across chunk boundaries then recover exact lines and tail without replay`() = runTest {
        val log = "😀" + "a".repeat(16_379) + "ERROR one\r\n" + "b".repeat(32_768) + "\nerror two ERROR three\rERROR last\n"
        var calls = 0
        val source = HistoryArchive(store, id).wrap(Tool("read_log", "") {
            calls++
            listOf(UIMessagePart.Text(log))
        })
        val call = UIMessagePart.Tool("call", source.name, args, source.execute(JsonInstant.parseToJsonElement(args)), stepIndex = 7)
        val other = call.copy(input = """{"path":"other"}""", output = listOf(UIMessagePart.Text("ERROR elsewhere")))
        selected = listOf(UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Text("ERROR in body"), call, other, other.copy(toolName = "different", input = args),
        )))
        val tool = createConversationHistoryTool(reader)
        suspend fun execute(input: JsonObject): JsonObject {
            val output = tool.execute(input).single() as UIMessagePart.Text
            return JsonInstant.parseToJsonElement(output.text).jsonObject
        }
        val results = mutableListOf<JsonObject>()
        var offset = 0
        repeat(2) {
            val page = execute(buildJsonObject {
                put("action", "search"); put("query", "error"); put("tool", source.name); put("path", "logs/")
                put("limit", 2); put("offset", offset)
            })
            assertEquals(JsonPrimitive("hits"), page["offset_unit"])
            results += page.getValue("results").jsonArray.map { it.jsonObject }
            offset = page["next_offset"]?.jsonPrimitive?.content?.toInt() ?: -1
            assertEquals(if (it == 0) 2 else -1, offset)
        }
        assertEquals(listOf(1, 3, 3, 4), results.map { it.getValue("line").jsonPrimitive.content.toInt() })
        assertEquals(Regex("ERROR", RegexOption.IGNORE_CASE).findAll(log).map { it.range.first }.toList(),
            results.map { it.getValue("match_offset").jsonPrimitive.content.toInt() })
        val ref = results.last().getValue("ref").jsonPrimitive.content
        val legacy = "history://archive/${call.archive()!!.archiveId}"
        assertTrue(ref.length < legacy.length && ref in (call.output.single() as UIMessagePart.Text).text)
        for (row in results) {
            assertEquals(JsonPrimitive(ref), row["ref"])
            assertEquals(JsonPrimitive("UTF-16"), row["offset_unit"])
            assertEquals(JsonPrimitive("/workspace/logs/build.txt"), row["path"])
            val start = row.getValue("offset").jsonPrimitive.content.toInt()
            assertTrue(log.startsWith(row.getValue("snippet").jsonPrimitive.content, start))
        }
        val last = execute(buildJsonObject {
            put("action", "read"); put("ref", ref); put("start_line", 4); put("end_line", 4)
        })
        assertEquals(JsonPrimitive("ERROR last\n"), last["content"])
        assertEquals(JsonPrimitive(false), last["has_more"])
        assertEquals(JsonPrimitive("RETURNED"), last["state"])
        assertEquals(JsonPrimitive("call"), last["call_id"])
        assertEquals(JsonPrimitive(7), last["step_index"])
        val legacyPage = execute(buildJsonObject {
            put("action", "read"); put("ref", legacy); put("limit", 11); put("tail", true)
        })
        assertEquals(JsonPrimitive("ERROR last\n"), legacyPage["content"])
        assertEquals(last["ref"], legacyPage["ref"])
        val callRef = last.getValue("call_ref").jsonPrimitive.content
        assertTrue(reader.read(callRef).content.contains(args))
        assertEquals(ref, reader.read(callRef).source.outputRef)
        assertEquals(1, calls)
    }

    @Test
    fun `line range pagination is absolute bounded and lossless for long unicode lines and split CRLF`() = runTest {
        val first = "x".repeat(16_383) + "\r\n"
        val middle = "a" + "🍎".repeat(16_001) + "\r\n"
        val message = UIMessage.user(first + middle + "last")
        selected = listOf(message)
        val ref = message.bodyRef()
        val result = StringBuilder()
        do {
            val page = reader.read(ref, if (result.isEmpty()) 0 else first.length + result.length,
                limit = Int.MAX_VALUE, startLine = 2, endLine = 2)
            assertEquals(first.length + result.length, page.offset)
            assertTrue(page.content.length in 1..16_000)
            assertEquals(page.content, page.content.encodeToByteArray(throwOnInvalidSequence = true).decodeToString())
            result.append(page.content)
        } while (page.hasMore)
        assertEquals(middle, result.toString())
        val legacy = reader.read("history://message/${message.id}", startLine = 3)
        assertEquals("last", legacy.content)
        assertEquals(ref, legacy.ref)
        assertEquals("", reader.read(ref, startLine = 4).content)
        assertTrue(runCatching { reader.read(ref, startLine = 3, endLine = 2) }.isFailure)
        assertTrue(runCatching { reader.read(ref, offset = 1, tail = true) }.isFailure)
        assertEquals(20, reader.search("🍎", limit = Int.MAX_VALUE).hits.size)
    }

    @Test
    fun `refs follow evidence rather than positions and reject edits ambiguity and noncommitted sources`() = runTest {
        val call = UIMessagePart.Tool("dup", "read", args, listOf(UIMessagePart.Text("first result")))
        val other = call.copy(output = listOf(UIMessagePart.Text("second result")), outcomeUnknown = true)
        val server = UIMessagePart.ServerTool("dup", "search", JsonInstant.parseToJsonElement(args),
            JsonPrimitive("server result"), ServerToolStatus.FAILED)
        val body = UIMessagePart.Text("original text")
        val reply = UIMessage.assistant("").copy(parts = listOf(body, call, other, server))
        selected = listOf(reply)
        val hits = reader.search("result").hits
        assertEquals(3, hits.map { it.ref }.distinct().size)
        val (first, second, third) = hits.map { it.ref }
        val text = reader.search("original").hits.single().ref
        assertEquals(listOf(first, second), reader.search("", tool = "read", path = "build.txt").hits.map { it.ref })
        assertTrue(runCatching { reader.read(historyRef(reply.id, "dup", 1)) }.isFailure)
        val moved = reply.copy(parts = listOf(server, other, body, call))
        selected = listOf(JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(moved)), UIMessage.user("later"))
        assertEquals(reader.read(partRef(reply.id, 3)).content, reader.read(first).content)
        assertTrue(reader.read(first).content.endsWith("first result"))
        assertEquals("UNKNOWN", reader.read(second).source.state)
        assertEquals("FAILED", reader.read(third).source.state)
        assertTrue(reader.read(third).content.contains("server result"))
        assertEquals("original text", reader.read(text).content)
        selected = listOf(reply.copy(parts = listOf(body.copy(text = "edited"), call.copy(input = "{}"), other, server)))
        for (stale in listOf(first, text)) assertTrue(runCatching { reader.read(stale) }.isFailure)
        selected = listOf(reply.copy(parts = listOf(call, call)))
        assertTrue(runCatching { reader.read(first) }.isFailure)
        selected = listOf(reply.copy(committedPartCount = 1, stopReason = AssistantStopReason.RUNNING),
            UIMessage.system("system result"), UIMessage.user("synthetic result").copy(isSynthetic = true))
        assertTrue(reader.search("result").hits.isEmpty())
        assertTrue(runCatching { reader.read(first) }.isFailure)
    }

    @Test
    fun `input hits do not mask archived output or authorize a second hand copy of a result`() = runTest {
        val archive = store.write(id, "build.txt output")
        val call = UIMessagePart.Tool("id", "test", args, listOf(UIMessagePart.Text("preview", archive.metadata)))
        val recall = call.copy(toolName = "conversation_history", output = listOf(UIMessagePart.Text("build.txt copied")))
        val message = UIMessage.assistant("").copy(parts = listOf(call, recall))
        selected = listOf(message)
        val hits = reader.search("build.txt").hits
        assertEquals(listOf(historyRef(message.id, call), archiveRef(archive.archiveId)), hits.map { it.ref })
        for (hit in hits) assertEquals("build.txt", reader.read(hit.ref, hit.matchOffset, 9).content)
        selected = listOf(message.copy(parts = listOf(recall)))
        assertTrue(reader.search("build.txt").hits.isEmpty())
        val tool = createConversationHistoryTool(reader)
        val input = buildJsonObject { put("action", "read"); put("ref", historyRef(message.id, recall)) }
        assertTrue(runCatching { tool.execute(input) }.isFailure)
    }

    @Test
    fun `archive conflicts and live scope changes fail closed while local damage does not hide unrelated hits`() = runTest {
        val archive = store.write(id, "saved result")
        val call = UIMessagePart.Tool("id", "test", "{}", listOf(UIMessagePart.Text("preview", archive.metadata)))
        val ref = archiveRef(archive.archiveId)
        val reply = UIMessage.assistant("").copy(parts = listOf(call))
        selected = listOf(reply, reply.copy(id = Uuid.random()))
        assertTrue(runCatching { reader.read(ref) }.isFailure)
        assertTrue(runCatching { reader.read("history://archive/${archive.archiveId}") }.isFailure)
        var access = 0
        val changing = ConversationHistoryReader(store, id) { if (access++ == 0) listOf(reply) else emptyList() }
        assertTrue(runCatching { changing.read(ref) }.isFailure)
        access = 0
        assertTrue(runCatching { changing.search("result") }.isFailure)
        selected = listOf(UIMessage.user("result here"), reply)
        temp.root.resolve("$id/${archive.archiveId}.txt").writeText("wrong result from a damaged archive")
        assertTrue(runCatching { reader.read(ref) }.isFailure)
        val search = reader.search("result")
        assertEquals("result here", search.hits.single().snippet)
        assertNull(search.nextOffset)
        assertTrue(reader.search("wrong").hits.isEmpty())
    }
}
