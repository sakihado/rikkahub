package me.rerere.rikkahub.data.ai.history

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolExecutionOwner
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryTool
import me.rerere.rikkahub.data.ai.transformers.applyHistoryTrim
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.manualTrim
import me.rerere.rikkahub.data.model.ConversationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class ToolOutputStoreTest {
    @get:Rule
    val temporary = TemporaryFolder()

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
    fun `archives can be read searched and deleted by conversation`() = runTest {
        val store = ToolOutputStore.inDirectory(temporary.root)
        val conversationId = Uuid.random()
        val archive = store.write(conversationId, "header\nneedle\nfooter")

        assertEquals("header\nneedle\nfooter", store.read(conversationId, archive.archiveId, 0, 100))
        assertEquals("needle", store.read(conversationId, archive.archiveId, 7, 6))
        assertTrue(store.search(conversationId, archive.archiveId, "needle")!!.snippet.contains("needle"))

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
        var selected = history.original
        val reopened = ToolOutputStore.inDirectory(temporary.root)
        val reader = ConversationHistoryReader(reopened, id) { selected }
        assertTrue(createConversationHistoryTool(reader).isReadOnly)
        val hit = reader.search("uniqueneedle").single()
        assertEquals("history://archive/${archive.archiveId}", hit.ref)
        assertEquals(tool.owner, hit.owner)
        val archivePage = reader.read(hit.ref, hit.offset)
        assertEquals(tool.owner, archivePage.owner)
        assertTrue(archivePage.content.contains("UniqueNeedle"))
        val ref = historyRef(original.id, tool.toolCallId, 0)
        val pages = StringBuilder()
        do {
            val page = reader.read(ref, pages.length, 12_000)
            assertEquals(tool.owner, page.owner)
            pages.append(page.content)
            assertTrue(page.content.isNotEmpty())
        } while (page.hasMore)
        assertEquals(data, pages.toString().substringAfter("output:\n"))
        val fakePath = "/tool_outputs/$id/${archive.archiveId}.txt"
        val other = original.copy(id = Uuid.random(), parts = listOf(tool.copy(output = listOf(UIMessagePart.Text(fakePath)))))
        selected = listOf(other)
        assertTrue(reader.search("UniqueNeedle").isEmpty())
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
        val ref = historyRef(message.id, "", 1)
        assertTrue((marker.output.single() as UIMessagePart.Text).text.contains(ref))
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(temporary.root), Uuid.random()) {
            history.compacted(1, "handoff").original
        }
        assertEquals(ref, reader.search("saved result").single().ref)
        assertTrue(reader.read(ref).content.endsWith(output))
        assertEquals("old reply", reader.read(reader.search("old reply").single().ref).content)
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
