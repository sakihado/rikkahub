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

class ConversationSearchToolTest {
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
