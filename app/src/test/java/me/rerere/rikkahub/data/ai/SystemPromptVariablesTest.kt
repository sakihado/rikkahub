package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.conversationRole
import me.rerere.rikkahub.data.repository.conversationEntityToConversation
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

class SystemPromptVariablesTest {
    private val variables = SystemPromptVariables(
        character = "A {{user}}", modelName = "Model", date = "Oct 9", locale = "English",
        timezone = "UTC", deviceInfo = "Test phone", systemVersion = "SDK 36", user = "Kai",
    )

    @Test
    fun `only the eight system variables expand in a single pass for either prompt source`() {
        val raw = "{{char}} {{model_name}} {{cur_date}} {{locale}} {{timezone}} {{device_info}} {{system_version}} {{user}}"
        val expected = "A {{user}} Model Oct 9 English UTC Test phone SDK 36 Kai"
        val literal = " {{foo}} {{nickname}} {{model_id}} {user} {{USER}} {% if %} {{ message }}"
        val assistant = Assistant(systemPrompt = raw + literal)
        repeat(3) {
            assertEquals(expected + literal, variables.resolve(assistant.conversationRole(), null))
            val enabled = assistant.copy(allowConversationSystemPrompt = true)
            assertEquals("override $expected$literal", variables.resolve(enabled.conversationRole(), "override $raw$literal"))
            assertEquals(expected + literal, variables.resolve(enabled.conversationRole(), "  "))
        }
    }

    @Test
    fun `legacy settings and conversation JSON decode but never rewrite evidence or expand tool and memory text`() {
        val assistantId = Uuid.random()
        val book = Uuid.random()
        val mode = Uuid.random()
        val pattern = Uuid.random()
        val settings = JsonInstant.decodeFromString<Settings>("""{
            "assistantId":"$assistantId",
            "assistants":[{"id":"$assistantId","name":"Assistant","systemPrompt":"Hi {{user}}",
              "messageTemplate":"MUTATED {{ message }}", "lorebookIds":["$book"], "modeInjectionIds":["$mode"],
              "regexes":[{"id":"$pattern","findRegex":"keep","replaceString":"MUTATED","affectingScope":["USER","ASSISTANT"]}]}],
            "modeInjections":[{"id":"$mode","content":"MUTATED"}],
            "lorebooks":[{"id":"$book","entries":[{"constantActive":true,"content":"MUTATED"}]}]
        }""")
        val assistant = settings.assistants.single()
        assertEquals("MUTATED {{ message }}", assistant.messageTemplate)
        assertEquals(pattern, assistant.regexes.single().id)
        assertEquals(setOf(book), assistant.lorebookIds)
        assertEquals(setOf(mode), assistant.modeInjectionIds)
        assertEquals(assistant, JsonInstant.decodeFromString<Settings>(JsonInstant.encodeToString(settings)).assistants.single())
        val row = ConversationEntity(
            id = Uuid.random().toString(), assistantId = assistantId.toString(), title = "Legacy", nodes = "[]",
            createAt = 0, updateAt = 0, chatSuggestions = "[]", isPinned = false,
            modeInjectionIds = """["$mode"]""", lorebookIds = """["$book"]""",
            config = """{"enableWebSearch":true,"oldRpSetting":"legacy"}""",
        )
        val chat = conversationEntityToConversation(row, emptyList())
        assertEquals(setOf(book), chat.lorebookIds)
        assertEquals(setOf(mode), chat.modeInjectionIds)
        assertEquals(true, chat.config?.enableWebSearch)

        val literal = "```\n{{user}} {% if %} keep\n```\r\n"
        val raw = listOf(
            UIMessage.user(literal),
            UIMessage.assistant(literal).copy(parts = listOf(
                UIMessagePart.Reasoning(literal, metadata = buildJsonObject { put("signature", literal) }),
                UIMessagePart.Text(literal),
                UIMessagePart.Tool("call", "test", """{"input":"{{user}}"}""", output = listOf(UIMessagePart.Text(literal))),
            )),
            UIMessage.user(literal).copy(parts = listOf(UIMessagePart.Document("file:///{{user}}", "{{char}}.txt"))),
        )
        val before = JsonInstant.encodeToString(raw)
        val output = assembleChatInput(
            resolvedPrompt = variables.resolve(assistant.conversationRole(), null), memory = "memory: {{char}}",
            toolPrompts = listOf("tool: {{user}}"), book = null, history = raw,
        )
        assertEquals("Hi Kai\nmemory: {{char}}\ntool: {{user}}", output.first().toText())
        assertEquals(before, JsonInstant.encodeToString(output.drop(1)))
        raw.forEachIndexed { i, original -> assertSame(original, output[i + 1]) }
    }
}
