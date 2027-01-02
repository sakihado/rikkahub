package me.rerere.rikkahub.data.ai.history

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryTool
import me.rerere.rikkahub.data.ai.tools.local.ANDROID_SHELL_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.buildAndroidShellTool
import me.rerere.rikkahub.data.ai.transformers.applyHistoryTrim
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.manualTrim
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.hostshell.HostShellResult
import me.rerere.rikkahub.hostshell.ShellApprovalStore
import me.rerere.rikkahub.service.toolArchiveIds
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class ToolOutputStoreTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `foreground shell preserves JSON and shares the head tail budget without losing captured output`() = runTest {
        val store = ToolOutputStore.inDirectory(temporary.root)
        val conversation = Uuid.random()
        val archive = HistoryArchive(store, conversation)
        val long = "start\n" + "☀".repeat(40000) + "\nlast line"
        for ((out, err) in listOf(long to long, long to "short", "" to long, long to "")) {
            val full = buildJsonObject {
                put("exitCode", 7)
                put("stdout", out)
                put("stderr", err)
                put("timedOut", true)
                if (err.isNotEmpty()) put("truncated", true)
            }.toString()
            var calls = 0
            val shell = archive.wrap(Tool("workspace_shell", "") { calls++; listOf(UIMessagePart.Text(full)) })
            val result = shell.execute(buildJsonObject {})
            val tool = UIMessagePart.Tool("id", shell.name, "{}", output = result)
            val json = JsonInstant.parseToJsonElement((result.single() as UIMessagePart.Text).text).jsonObject
            val stdout = json.getValue("stdout").jsonPrimitive.content
            val stderr = json.getValue("stderr").jsonPrimitive.content
            assertEquals(4096, stdout.length + stderr.length)
            for ((raw, shown) in listOf(out to stdout, err to stderr)) {
                if (raw == long) {
                    assertTrue(shown.startsWith("start\n") && shown.endsWith("last line"))
                    assertTrue(shown.contains("omitted"))
                } else assertEquals(raw, shown)
            }
            assertEquals("7", json.getValue("exitCode").jsonPrimitive.content)
            assertEquals("true", json.getValue("timedOut").jsonPrimitive.content)
            assertEquals(err.isNotEmpty(), "truncated" in json)
            val ref = json.getValue("archiveRef").jsonPrimitive.content
            assertEquals(archiveRef(checkNotNull(tool.archive()?.archiveId)), ref)
            val message = UIMessage.assistant("").copy(parts = listOf(tool))
            val reader = ConversationHistoryReader(store, conversation) { listOf(message) }
            assertEquals(full.takeLast(100), reader.read(ref, full.length - 100).content)
            assertEquals(1, calls)
        }
    }

    @Test
    fun `generic preview preserves unicode boundaries and leaves small outputs and background tasks intact`() = runTest {
        val archive = HistoryArchive(ToolOutputStore.inDirectory(temporary.root), Uuid.random())
        val raw = "open" + "😀".repeat(20000) + "end"
        val tool = archive.wrap(Tool("other", "") { listOf(UIMessagePart.Text(raw)) })
        val shown = (tool.execute(buildJsonObject {}).single() as UIMessagePart.Text).text
        assertTrue(shown.contains("open") && shown.endsWith("end"))
        assertTrue(shown.contains("omitted"))
        assertEquals(shown, shown.encodeToByteArray(throwOnInvalidSequence = true).decodeToString())
        for (text in listOf("x".repeat(MAX_TOOL_OUTPUT_CHARS), """{"task_id":"bg","status":"running"}""")) {
            val small = listOf(UIMessagePart.Text(text))
            val shell = archive.wrap(Tool("workspace_shell", "") { small })
            assertEquals(small, shell.execute(buildJsonObject {}))
        }
    }

    @Test
    fun `fork owns only its archived results even after deleting the source`() = runTest {
        val store = ToolOutputStore.inDirectory(temporary.root)
        val source = Uuid.random()
        val destination = Uuid.random()
        val included = store.write(source, "saved output")
        val future = store.write(source, "later message")
        store.copyReferenced(source, destination, setOf(included.archiveId))
        store.deleteConversation(source)
        assertEquals("saved output", store.read(destination, included.archiveId, 0, 100))
        assertTrue(runCatching { store.read(destination, future.archiveId, 0, 100) }.isFailure)
    }

    @Test
    fun `android shell large stdout and stderr keep JSON preview and full paged result across a fork`() = runTest {
        val root = temporary.newFolder("conversation_tool_archives")
        val store = ToolOutputStore.inDirectory(root)
        val source = Uuid.random()
        val stdout = "console \"value\"\n进度\n".repeat(5500) + "last stdout"
        val stderr = "stderr: sample\n".repeat(1900) + "last stderr"
        val captured = HostShellResult(42, stdout.toByteArray(), stderr.toByteArray(), timedOut = true,
            truncated = true, effectiveIdentity = "fixture-shell")
        val archive = HistoryArchive(store, source)
        var executions = 0
        val tool = archive.wrap(buildAndroidShellTool(ShellApprovalStore(), source, archive::retainShellResult) { _, _, _ ->
            executions++
            captured
        })
        val output = tool.execute(buildJsonObject { put("command", "echo fixture") })
        val call = UIMessagePart.Tool("call", ANDROID_SHELL_TOOL_NAME, "{}", output = output)
        val previewPart = output.single() as UIMessagePart.Text
        val preview = JsonInstant.parseToJsonElement(previewPart.text).jsonObject
        assertEquals(1, executions)
        assertTrue(previewPart.text.length < 32 * 1024)
        assertEquals("42", preview.getValue("exitCode").jsonPrimitive.content)
        assertEquals("fixture-shell", preview.getValue("identity").jsonPrimitive.content)
        assertEquals("true", preview.getValue("timedOut").jsonPrimitive.content)
        assertEquals("true", preview.getValue("truncated").jsonPrimitive.content)
        assertEquals(stdout.take(4096), preview.getValue("stdout").jsonPrimitive.content)
        assertEquals(stderr.take(1024), preview.getValue("stderr").jsonPrimitive.content)
        assertFalse("savedOutputPath" in preview)
        assertFalse(previewPart.text.contains("/tool_outputs/"))
        val id = checkNotNull(call.archive()?.archiveId)
        val ref = preview.getValue("archiveRef").jsonPrimitive.content
        assertEquals(archiveRef(id), ref)
        assertEquals(setOf(id), store.listArchiveIds(source))
        assertTrue(root.resolve("$source/$id.txt").isFile)

        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(call))
        val future = store.write(source, "not part of this fork")
        val later = message.copy(id = Uuid.random(), parts = listOf(call.copy(toolCallId = "later",
            output = listOf(UIMessagePart.Text("later", metadata = future.metadata)))))
        val original = Conversation.ofId(source, messages = listOf(MessageNode.of(message), MessageNode.of(later)))
        val fork = checkNotNull(original.fork(message.id, emptySet()) { error("no attachments") })
        assertEquals(setOf(id), fork.toolArchiveIds())
        val before = ConversationHistoryReader(store, source) { original.currentMessages }
        val assembled = StringBuilder()
        do {
            val page = before.read(ref, offset = assembled.length, limit = 8_000)
            assertTrue(page.content.isNotEmpty())
            assembled.append(page.content)
        } while (page.hasMore)
        assertTrue(assembled.length > 60_000)
        val full = JsonInstant.parseToJsonElement(assembled.toString()).jsonObject
        assertEquals(stdout, full.getValue("stdout").jsonPrimitive.content)
        assertEquals(stderr, full.getValue("stderr").jsonPrimitive.content)
        assertEquals("42", full.getValue("exitCode").jsonPrimitive.content)

        store.copyReferenced(source, fork.id, fork.toolArchiveIds())
        assertTrue(store.deleteConversation(source))
        val after = ConversationHistoryReader(ToolOutputStore.inDirectory(root), fork.id) { fork.currentMessages }
        assertEquals(setOf(id), store.listArchiveIds(fork.id))
        val tail = after.read(ref, limit = 128, tail = true)
        assertEquals(assembled.takeLast(128).toString(), tail.content)
        assertEquals(tail.content, after.read("history://archive/$id", assembled.length - 128, 128).content)
        val callRef = historyRef(message.id, call)
        assertEquals(callRef, tail.source.callRef)
        assertEquals(tail.content, after.read(callRef, limit = 128, tail = true).content)
        assertTrue(runCatching { after.read("history://archive/${future.archiveId}") }.isFailure)
        assertTrue(runCatching { before.read(ref) }.isFailure)
        assertEquals(1, executions)
    }

    @Test
    fun `android shell small output and archive IO failure return original JSON without replay`() = runTest {
        val root = temporary.newFolder("shell_outputs")
        val store = ToolOutputStore.inDirectory(root)
        val conversationId = Uuid.random()
        val archive = HistoryArchive(store, conversationId)
        var stdout = "short output"
        var executions = 0
        val tool = archive.wrap(buildAndroidShellTool(ShellApprovalStore(), conversationId, archive::retainShellResult) { _, _, _ ->
            executions++
            HostShellResult(0, stdout.toByteArray(), byteArrayOf())
        })
        val args = buildJsonObject { put("command", "echo fixture") }
        val small = tool.execute(args).single() as UIMessagePart.Text
        assertEquals("short output", JsonInstant.parseToJsonElement(small.text).jsonObject.getValue("stdout").jsonPrimitive.content)
        assertNull(small.metadata)
        assertEquals(emptySet<String>(), store.listArchiveIds(conversationId))

        // A file at the conversation directory makes archive creation fail without touching permissions.
        assertTrue(root.resolve(conversationId.toString()).createNewFile())
        stdout = "large result\n".repeat(4000)
        val original = tool.execute(args).single() as UIMessagePart.Text
        assertEquals(2, executions)
        assertNull(original.metadata)
        assertEquals(stdout, JsonInstant.parseToJsonElement(original.text).jsonObject.getValue("stdout").jsonPrimitive.content)
    }

    @Test
    fun `archives can be read searched and deleted by conversation`() = runTest {
        val store = ToolOutputStore.inDirectory(temporary.root)
        val conversationId = Uuid.random()
        val archive = store.write(conversationId, "header\nneedle\nfooter")

        assertEquals("header\nneedle\nfooter", store.read(conversationId, archive.archiveId, 0, 100))
        assertEquals("needle", store.read(conversationId, archive.archiveId, 7, 6))
        val tool = UIMessagePart.Tool("1", "test", "{}", listOf(UIMessagePart.Text("preview", metadata = archive.metadata)))
        val message = UIMessage.assistant("").copy(parts = listOf(tool))
        val reader = ConversationHistoryReader(store, conversationId) { listOf(message) }
        assertTrue(reader.search("needle").hits.single().snippet.contains("needle"))

        val large = "a".repeat(20_000) + "needle" + "z".repeat(20_000)
        val largeArchive = store.write(conversationId, large)
        assertEquals("needle", store.read(conversationId, largeArchive.archiveId, 20_000, 6))
        assertEquals(large.takeLast(7), store.read(conversationId, largeArchive.archiveId, large.length - 7, 20))
        assertEquals("", store.read(conversationId, largeArchive.archiveId, large.length, 20))

        store.deleteConversation(conversationId)
        assertFalse(temporary.root.resolve(conversationId.toString()).exists())
    }

    @Test
    fun `archive recall survives reopening but never follows a path or another branch`() = runTest {
        val store = ToolOutputStore.inDirectory(temporary.root)
        val id = Uuid.random()
        val data = "a".repeat(32_766) + "UniqueNeedle" + "b".repeat(5000)
        val archive = store.write(id, data)
        val tool = UIMessagePart.Tool(
            toolCallId = "call_1", toolName = "workspace_shell", input = "{}",
            output = listOf(UIMessagePart.Text("preview", metadata = archive.metadata)),
            owner = ToolExecutionOwner.ACP_REMOTE_AGENT,
        )
        val original = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool))
        val history = ContextHistory(listOf(original), ConversationContext()).compacted(1, "handoff")
        assertTrue(history.checkpoints.isEmpty()) // A remote-only range cannot create an empty stage.
        assertEquals(listOf(original), history.active)
        var selected = history.original
        val reopened = ToolOutputStore.inDirectory(temporary.root)
        val reader = ConversationHistoryReader(reopened, id) { selected }
        assertTrue(createConversationHistoryTool(reader).isReadOnly)
        val hit = reader.search("uniqueneedle").hits.single()
        assertEquals(archiveRef(archive.archiveId), hit.ref)
        assertEquals(tool.owner, hit.source.owner)
        val archivePage = reader.read(hit.ref, hit.offset)
        assertEquals(tool.owner, archivePage.source.owner)
        assertTrue(archivePage.content.contains("UniqueNeedle"))
        val ref = historyRef(original.id, tool.toolCallId, 0)
        val pages = StringBuilder()
        do {
            val page = reader.read(ref, pages.length, 12_000)
            assertEquals(tool.owner, page.source.owner)
            pages.append(page.content)
            assertTrue(page.content.isNotEmpty())
        } while (page.hasMore)
        assertEquals(data, pages.toString().substringAfter("output:\n"))
        val fakePath = "/tool_outputs/$id/${archive.archiveId}.txt"
        val other = original.copy(id = Uuid.random(), parts = listOf(tool.copy(output = listOf(UIMessagePart.Text(fakePath)))))
        selected = listOf(other)
        assertTrue(reader.search("UniqueNeedle").hits.isEmpty())
        assertTrue(reader.read(historyRef(other.id, tool.toolCallId, 0)).content.endsWith(fakePath))
        assertTrue(runCatching { reader.read(hit.ref) }.isFailure)
        assertTrue(runCatching { reader.read(ref) }.isFailure)
        assertTrue(runCatching { reopened.read(Uuid.random(), archive.archiveId) }.isFailure)
        assertTrue(runCatching { reopened.read(id, "../invalid") }.isFailure)
    }

    @Test
    fun `trim marker with no tool id resolves to original before checkpoint`() = runTest {
        val output = "saved result".repeat(128)
        val tool = UIMessagePart.Tool(
            toolCallId = "", toolName = "workspace_shell", input = "{}",
            output = listOf(UIMessagePart.Text(output)),
        )
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("old reply"), tool))
        val history = ContextHistory(listOf(message), ConversationContext()).manualTrim(null, 0)
        val marker = applyHistoryTrim(history.active).single().parts[1] as UIMessagePart.Tool
        val ref = historyRef(message.id, tool)
        assertTrue((marker.output.single() as UIMessagePart.Text).text.contains(ref))
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(temporary.root), Uuid.random()) {
            history.compacted(1, "handoff").original
        }
        assertEquals(ref, reader.search("saved result").hits.first().ref)
        assertEquals(reader.read(partRef(message.id, 1)).content, reader.read(ref).content)
        assertTrue(reader.read(ref).content.endsWith(output))
        assertEquals("old reply", reader.read(reader.search("old reply").hits.single().ref).content)
    }

    @Test
    fun `selective archive deletion removes only targeted files and tidies empty conversation directory`() = runTest {
        val store = ToolOutputStore.inDirectory(temporary.root)
        val conversationId = Uuid.random()
        val first = store.write(conversationId, "first archive")
        val second = store.write(conversationId, "second archive")
        assertEquals(setOf(first.archiveId, second.archiveId), store.listArchiveIds(conversationId))

        assertTrue(store.deleteArchives(conversationId, setOf(first.archiveId, "../ignored")))
        assertEquals(setOf(second.archiveId), store.listArchiveIds(conversationId))
        assertEquals("second archive", store.read(conversationId, second.archiveId))

        assertTrue(store.deleteArchives(conversationId, setOf(second.archiveId)))
        assertEquals(emptySet<String>(), store.listArchiveIds(conversationId))
        assertFalse(temporary.root.resolve(conversationId.toString()).exists())
    }
}
