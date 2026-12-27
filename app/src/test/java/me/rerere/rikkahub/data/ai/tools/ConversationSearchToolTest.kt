package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertTrue

class ConversationSearchToolTest {
    @Test fun `memory search and read cannot expand a shared store beyond the admitted batch`() = runTest {
        val visible = UIMessage.user("admitted")
        val hidden = UIMessage.user("excluded")
        val future = UIMessage.user("not-yet-admitted")
        val chat = Conversation.ofId(Uuid.random()).let { it.copy(
            messageNodes = listOf(visible.toMessageNode(), hidden.toMessageNode(), future.toMessageNode()),
            contextState = it.contextState.copy(excludedMessages = setOf(hidden.id)),
        ) }
        val other = chat.copy(id = Uuid.random())
        val tools = createMemoryConversationTools(listOf(MemoryMaterial(chat, chat.dialogueMessages().withIndex().take(1)))) { _, roles, ids ->
            assertEquals(setOf(chat.assistantId), roles)
            assertEquals(setOf(chat.id), ids)
            fun hit(id: Uuid, message: UIMessage, text: String) =
                MessageSearchResult("n", message.id.toString(), id.toString(), "", Instant.EPOCH, text)
            listOf(hit(other.id, visible, "unauthorized"), hit(chat.id, hidden, "excluded"),
                hit(chat.id, future, "not-yet-admitted"), hit(chat.id, visible, "admitted"))
        }
        suspend fun run(name: String, body: String) = tools.single { it.name == name }.execute(Json.parseToJsonElement(body))
            .single().let { (it as UIMessagePart.Text).text }
        val search = run("conversation_search", """{"query":"x"}""")
        val read = run("conversation_read", """{"conversation_id":"${chat.id}"}""")
        for (result in listOf(search, read)) {
            assertTrue("admitted" in result && "unauthorized" !in result && "excluded" !in result && "not-yet-admitted" !in result)
        }
        assertTrue(runCatching { run("conversation_read", """{"conversation_id":"${other.id}"}""") }.isFailure)
    }

    @Test
    fun `typed search keeps the wire contract and result limits`() = runTest {
        val tool = conversationSearchTool { query ->
            assertEquals("topic", query)
            List(60) { MessageSearchResult("n", "m", "c", "", Instant.EPOCH, "[topic]") }
        }
        val schema = tool.parameters() as InputSchema.Obj
        assertEquals(listOf("query"), schema.required)
        assertEquals(listOf("query", "limit"), schema.properties.keys.toList())
        suspend fun search(limit: String = "") = tool.execute(
            Json.parseToJsonElement("""{"query":"topic"$limit}""")
        ).single().let { Json.parseToJsonElement((it as UIMessagePart.Text).text).jsonArray }

        val default = search()
        assertEquals(15, default.size)
        assertEquals(setOf("conversation_id", "title", "snippet", "date"), default.first().jsonObject.keys)
        assertEquals(15, search(",\"limit\":null").size)
        assertEquals(1, search(",\"limit\":0").size)
        assertEquals(50, search(",\"limit\":99").size)
        assertEquals(3, search(",\"limit\":\"3\"").size)
    }
}
