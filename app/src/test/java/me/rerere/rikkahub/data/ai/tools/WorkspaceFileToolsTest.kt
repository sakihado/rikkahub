package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.ApprovalGate.Requirement
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkahub.data.ai.history.HistoryArchive
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.ui.components.message.tools.EditFileToolUI
import me.rerere.rikkahub.ui.components.message.tools.ReadFileToolUI
import me.rerere.rikkahub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.generateUnifiedDiff
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class WorkspaceFileToolsTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private val layout = WorkspaceLayout("/workspace", listOf("/workspace"), readOnlyRoots = listOf("/upload"))
    private val path = "/workspace/example.kt"

    @Test
    fun `archive wrapper preserves text parallelism but image reads remain exclusive`() {
        val source = createReadFileTool(layout, { false }, { error("read") }, { error("image") })
        val store = ToolOutputStore.inDirectory(temporary.newFolder("archives"))
        val tool = HistoryArchive(store, Uuid.random()).wrap(source)
        fun canOverlap(file: String) = checkNotNull(tool.parallelRead)(buildJsonObject { put("path", file) })
        assertTrue(canOverlap(path))
        assertFalse(canOverlap("/workspace/image.PNG  "))
        assertFalse(canOverlap("/workspace/image.avif"))
        assertFalse(canOverlap("/workspace/../outside.txt"))
    }

    @Test
    fun `2000 source lines round trip through wrapped workspace_read_file without JSON truncation`() = runTest {
        val lines = (1..2000).map { i ->
            "    val source$i = \"中文 \\n escaped 🧩 $i\"\t// \"quoted\"" + if (i % 2 == 0) "\r\n" else "\n"
        }
        val source = lines.joinToString("")
        assertTrue(source.toByteArray().size > 60 * 1024)
        val file = temporary.newFile("example.kt").apply { writeText(source) }
        val store = ToolOutputStore.inDirectory(temporary.newFolder("archives"))
        val id = Uuid.random()
        val tool = HistoryArchive(store, id).wrap(createReadFileTool(layout, { false }, { file.readText() }, { error("image") }))
        assertEquals("workspace_read_file", tool.name)
        val schema = tool.parameters() as InputSchema.Obj
        assertEquals(listOf("path"), schema.required)
        assertTrue(schema.properties.keys.containsAll(listOf("offset", "limit")))
        val restored = StringBuilder()
        var offset = 1
        var pages = 0
        while (true) {
            val input = buildJsonObject {
                put("path", path)
                if (pages != 0) put("offset", offset)
            }
            val part = tool.execute(input).single() as UIMessagePart.Text
            assertNull(part.metadata)
            assertTrue(part.text.toByteArray().size <= 32 * 1024)
            val page = JsonInstant.parseToJsonElement(part.text).jsonObject
            assertEquals(path, page.getValue("path").jsonPrimitive.content)
            assertEquals(2000, page.getValue("totalLines").jsonPrimitive.int)
            assertEquals(offset, page.getValue("startLine").jsonPrimitive.int)
            val end = page.getValue("endLine").jsonPrimitive.int
            assertTrue(end in offset..2000)
            val text = page.getValue("text").jsonPrimitive.content
            assertEquals(lines.subList(offset - 1, end).joinToString(""), text)
            restored.append(text)
            pages++
            if (!page.getValue("hasMore").jsonPrimitive.boolean) {
                assertFalse("nextOffset" in page)
                assertEquals(2000, end)
                break
            }
            offset = page.getValue("nextOffset").jsonPrimitive.int
            assertEquals(end + 1, offset)
        }
        assertTrue(pages > 1)
        assertArrayEquals(file.readBytes(), restored.toString().toByteArray())
        assertEquals(emptySet<String>(), store.listArchiveIds(id))
    }

    @Test
    fun `line limits preserve blank lines CRLF and final text while image outputs stay unchanged`() = runTest {
        val image = listOf(UIMessagePart.Image(url = "fixture.png"), UIMessagePart.Text("image info"))
        var reads = 0
        val tool = createReadFileTool(layout, { false }, { reads++; "a\r\n\r\nb\rc" }, { image })
        suspend fun read(offset: Int, limit: Int): JsonObject {
            val output = tool.execute(buildJsonObject {
                put("path", path)
                put("offset", offset)
                put("limit", limit)
            }).single() as UIMessagePart.Text
            return JsonInstant.parseToJsonElement(output.text).jsonObject
        }
        val page = read(2, 2)
        assertEquals("\r\nb\r", page.getValue("text").jsonPrimitive.content)
        assertEquals(4, page.getValue("nextOffset").jsonPrimitive.int)
        assertEquals("c", read(4, Int.MAX_VALUE).getValue("text").jsonPrimitive.content)
        assertEquals("", read(5, 1).getValue("text").jsonPrimitive.content)
        assertTrue(runCatching { read(0, 1) }.isFailure)
        assertTrue(runCatching { read(1, -1) }.isFailure)
        assertEquals(image, tool.execute(buildJsonObject { put("path", "/workspace/a.PNG"); put("limit", 2) }))
        assertEquals(3, reads)
    }

    @Test
    fun `empty text and an oversized single line never produce an invalid page or a stuck cursor`() {
        val empty = JsonInstant.parseToJsonElement(workspaceTextPage(path, "", 1, 100)).jsonObject
        assertEquals(0, empty.getValue("totalLines").jsonPrimitive.int)
        assertEquals("", empty.getValue("text").jsonPrimitive.content)
        assertFalse("error" in empty)
        val source = "ok\n" + "\u0001".repeat(8000) + "\nafter"
        val first = JsonInstant.parseToJsonElement(workspaceTextPage(path, source, 1, 100)).jsonObject
        assertEquals("ok\n", first.getValue("text").jsonPrimitive.content)
        assertEquals(2, first.getValue("nextOffset").jsonPrimitive.int)
        val second = JsonInstant.parseToJsonElement(workspaceTextPage(path, source, 2, 100)).jsonObject
        assertTrue(second.getValue("error").jsonPrimitive.content.contains("Line 2"))
        assertFalse("nextOffset" in second)
        assertEquals("", second.getValue("text").jsonPrimitive.content)
        val context = ToolUIContext(UIMessagePart.Tool("read", "workspace_read_file", "{}"), JsonObject(emptyMap()), first, false)
        assertEquals("ok\n", ReadFileToolUI.textOf(context))
        assertNull(ReadFileToolUI.textOf(context.copy(content = second)))
    }

    @Test
    fun `third failed edit leaves original bytes untouched and three valid edits make one write and one full diff`() = runTest {
        val manager = WorkspaceManager(temporary.newFolder("workspaces"))
        manager.ensureWorkspace("fixture")
        val backend = manager.backend("fixture")
        val original = "begin\nword word\nend\n"
        val file = manager.filesDir("fixture").resolve("example.kt").apply { writeText(original) }
        var writes = 0
        val tool = createEditFileTool(backend.layout, { true }, { file.readText() }) { target, text ->
            writes++
            backend.writeAbsoluteText(target, text, overwrite = true)
        }
        assertEquals("workspace_edit_file", tool.name)
        val schema = tool.parameters() as InputSchema.Obj
        assertEquals(listOf("path"), schema.required)
        assertTrue("edits" in schema.properties && "old_text" in schema.properties)
        fun batch(last: String) = buildJsonObject {
            put("path", path)
            put("edits", JsonArray(listOf(edit("begin", "intermediate"), edit("word", "词", true), edit(last, "final"))))
        }
        val failure = runCatching { tool.execute(batch("not found")) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("Edit 3"))
        assertEquals(0, writes)
        assertArrayEquals(original.toByteArray(), file.readBytes())

        val input = batch("intermediate")
        assertEquals(Requirement.Confirm, tool.approvalPolicy!!.invoke(input))
        val pending = UIMessagePart.Tool("id", tool.name, input.toString(), approvalState = ToolApprovalState.Pending)
        val context = ToolUIContext(pending, input, content = null, loading = false)
        val preview = checkNotNull(EditFileToolUI.diffOf(context))
        assertTrue(preview.contains("+intermediate"))
        assertTrue(preview.contains("[replace_all]") && preview.contains("+词"))
        assertTrue(preview.indexOf("+final") > preview.indexOf("+词"))
        assertEquals(0, writes)
        val output = tool.execute(input)
        val expected = "final\n词 词\nend\n"
        assertEquals(1, writes)
        assertEquals(expected, file.readText())
        val part = output.single() as UIMessagePart.Text
        assertEquals(4, JsonInstant.parseToJsonElement(part.text).jsonObject.getValue("replacements").jsonPrimitive.int)
        val diff = checkNotNull(part.metadataAs<DiffMetadata>()?.diff)
        assertEquals(generateUnifiedDiff(original, expected, path), diff)
        assertFalse(diff.contains("intermediate"))
        assertEquals(diff, EditFileToolUI.diffOf(context.copy(tool = pending.copy(output = output))))
    }

    @Test
    fun `legacy pair works and malformed ambiguous or read only batches cannot write`() = runTest {
        var file = "a a"
        var writes = 0
        val tool = createEditFileTool(layout, { false }, { file }) { target, text ->
            writes++
            file = text
            WorkspaceFileEntry(target, "example.kt", false, text.length.toLong(), 0)
        }
        val pair = buildJsonObject { put("path", path); put("old_text", "a"); put("new_text", "x"); put("replace_all", true) }
        val denied = buildJsonObject { put("path", "/upload/frozen.kt"); put("edits", JsonArray(listOf(edit("a", "x")))) }
        assertTrue(tool.approvalPolicy!!.invoke(denied) is Requirement.Reject)
        val invalid = listOf(
            denied,
            buildJsonObject { put("path", path); put("edits", JsonArray(emptyList())) },
            JsonObject(pair + ("edits" to JsonArray(listOf(edit("a", "x"))))),
            buildJsonObject { put("path", path); put("edits", JsonArray(listOf(edit("a", "x")))) },
            buildJsonObject { put("path", path); put("edits", JsonArray(listOf(edit("", "x")))) },
        )
        for (input in invalid) assertTrue(runCatching { tool.execute(input) }.isFailure)
        assertEquals(0, writes)
        val cancelOut = buildJsonObject {
            put("path", path)
            put("edits", JsonArray(listOf(edit("a a", "b"), edit("b", "a a"))))
        }
        for (request in listOf(cancelOut, JsonObject(pair + ("new_text" to pair.getValue("old_text"))))) {
            val unchanged = tool.execute(request).single() as UIMessagePart.Text
            assertEquals("no_change", JsonInstant.parseToJsonElement(unchanged.text).jsonObject.getValue("status").jsonPrimitive.content)
            assertNull(unchanged.metadata)
        }
        assertEquals(0, writes)
        val result = tool.execute(pair).single() as UIMessagePart.Text
        assertEquals(2, JsonInstant.parseToJsonElement(result.text).jsonObject.getValue("replacements").jsonPrimitive.int)
        assertEquals("x x", file)
        assertEquals(1, writes)
    }

    private fun edit(old: String, new: String, replaceAll: Boolean = false) = buildJsonObject {
        put("old_text", old)
        put("new_text", new)
        if (replaceAll) put("replace_all", true)
    }

    @Test
    fun `workspace approvals bind only the current operation and the resource`() {
        val initial = me.rerere.rikkahub.data.db.entity.WorkspaceEntity(
            id = "id", name = "label", root = "root", createdAt = 1, updatedAt = 1,
        )
        val edit = initial.copy(updatedAt = 2, name = "renamed", toolApprovals = """{"workspace_read_file":true}""")
        assertEquals(initial.accessKey(), edit.accessKey())
        assertEquals(initial.accessKey("workspace_shell"), edit.accessKey("workspace_shell"))
        assertFalse(initial.accessKey("workspace_search") == edit.accessKey("workspace_search"))
        assertFalse(initial.accessKey("workspace_shell") == edit.copy(root = "replacement").accessKey("workspace_shell"))
    }
}
