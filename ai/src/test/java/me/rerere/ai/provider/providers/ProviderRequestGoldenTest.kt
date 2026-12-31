package me.rerere.ai.provider.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.InputSchema
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.reasoningOptions
import me.rerere.ai.provider.providers.openai.responseCapabilities
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.google.InteractionsAPI
import me.rerere.ai.provider.providers.google.thoughtSignatureOrigin
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.provider.providers.openai.resolveResponseProviderCapabilities
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.GoogleFileDataMetadata
import me.rerere.ai.ui.GoogleInteractionsMetadata
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/** Whole request bodies, upstream of Android logging and HTTP. No headers or live API calls. */
class ProviderRequestGoldenTest {
    private val client = OkHttpClient.Builder().addInterceptor { error("Unexpected HTTP call") }.build()
    private val call = UIMessagePart.Tool(
        toolCallId = "call_1",
        toolName = "lookup",
        input = """{"item":"blue"}""",
        output = listOf(UIMessagePart.Text("""{"count":2}""")),
        stepIndex = 1,
    )

    private fun params(modelId: String) = TextGenerationParams(
        model = Model(
            id = Uuid.parse("00000000-0000-4000-8000-000000000010"),
            modelId = modelId,
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
        ),
        tools = listOf(
            Tool(
                name = "lookup",
                description = "Count items",
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject { put("item", buildJsonObject { put("type", "string") }) },
                        required = listOf("item"),
                    )
                },
                execute = { error("History must not execute tools") },
            ),
        ),
        maxTokens = 2048,
        sessionId = "fixture-session",
    )

    private fun history(
        vararg parts: UIMessagePart,
        attachment: UIMessagePart? = null,
    ) = listOf(
        UIMessage.system("Only report counts."),
        UIMessage(role = MessageRole.USER, parts = listOfNotNull(UIMessagePart.Text("Blue?"), attachment)),
        UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList()),
    )

    private fun verify(fixture: String, actual: JsonObject) {
        val expected = checkNotNull(javaClass.getResource("/request-goldens/$fixture.json")).readText()
        assertEquals(fixture, json.parseToJsonElement(expected), actual)
    }

    @Test
    fun `projection matches final merge not just nominal effort`() {
        val api = ResponseAPI(client)
        val base = ProviderSetting.OpenAI(useResponseApi = true)
        val p = params("same").copy(reasoningLevel = ReasoningLevel.MAX, customBody = listOf(
            CustomBody("reasoning", buildJsonObject { put("effort", "low"); put("note", "secret") }),
            CustomBody("reasoning", buildJsonObject { put("other", "secret") }),
        ))
        for (locked in listOf(false, true)) {
            val setting = if (locked) base.copy(useResponseApi = false, clientCompat = ClientCompatProfile.CODEX) else base
            val plan = setting.reasoningOptions(p)
            check("secret" !in plan.toString())
            for ((level, expected) in plan.requests) {
                val body = api.buildRequestBody(setting.responseCapabilities(), emptyList(), p.copy(reasoningLevel = level), false)
                val actual = ((body["reasoning"] as? JsonObject)?.get("effort") as? JsonPrimitive)?.content
                assertEquals(actual, expected.fields["reasoning.effort"])
                assertEquals(locked, expected.protected)
            }
            assertEquals(if (locked) "max" else "low", plan.requested.fields["reasoning.effort"])
            assertEquals(!locked, plan.requested.overridden)
        }
    }

    @Test
    fun `minimal or budget and implicit auto follow the chosen Google protocol`() {
        val google = GoogleProvider(client)
        val build = google.javaClass.getDeclaredMethod("buildCompletionRequestBody", List::class.java,
            TextGenerationParams::class.java, ProviderSetting.Google::class.java).apply { isAccessible = true }
        for (model in listOf("gemini-3-pro-preview", "gemini-2.5-flash")) {
            val p = params(model)
            val setting = ProviderSetting.Google(useInteractionsApi = false)
            val preview = setting.reasoningOptions(p)
            val other = setting.copy(useInteractionsApi = true)
            val interactions = other.reasoningOptions(p)
            for ((level, projected) in preview.requests) {
                val selected = p.copy(reasoningLevel = level)
                val body = build.invoke(google, emptyList<UIMessage>(), selected, setting) as JsonObject
                val config = (body.getValue("generationConfig") as JsonObject).getValue("thinkingConfig") as JsonObject
                val actual = config.filterKeys { it != "includeThoughts" }.mapKeys { "generationConfig.thinkingConfig.${it.key}" }
                    .mapValues { (it.value as JsonPrimitive).content }
                assertEquals(actual, projected.fields)
                val encoded = InteractionsAPI(client).buildRequestBody(emptyList(), selected, false)
                val value = (encoded["generation_config"] as JsonObject)["thinking_level"] as? JsonPrimitive
                assertEquals(value?.content, interactions.requests.getValue(level).fields["generation_config.thinking_level"])
            }
            assertEquals(emptyMap<String, String>(), preview.requests.getValue(ReasoningLevel.AUTO).fields)
        }
    }

    @Test
    fun chatCompletions() {
        val api = ChatCompletionsAPI(client, KeyRoulette.default())
        val build = api.javaClass.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val messages = history(call, attachment = UIMessagePart.Image("data:image/png;base64,AQID"))
        val body = build.invoke(api, messages, params("gpt-4o"), ProviderSetting.OpenAI(), true)
        verify("chat-completions", body as JsonObject)
    }

    @Test
    fun responses() {
        val server = buildJsonObject {
            put("id", "ws_1")
            put("type", "web_search_call")
            put("status", "completed")
            put("action", buildJsonObject {
                put("type", "search")
                put("query", "blue")
            })
        }
        val messages = history(
            UIMessagePart.Reasoning("not replayed", metadata = OpenAIReasoningMetadata("rs_1", "sealed").toMetadata()),
            UIMessagePart.ServerTool(
                toolCallId = "ws_1",
                toolName = "web_search",
                status = ServerToolStatus.COMPLETED,
                metadata = ServerToolMetadata(ServerToolProtocol.OPENAI_RESPONSES, call = server).toMetadata(),
            ),
            call,
        )
        val capabilities = resolveResponseProviderCapabilities("api.openai.com")
        verify("responses", ResponseAPI(client).buildRequestBody(capabilities, messages, params("o3"), stream = true))
    }

    @Test
    fun generateContent() {
        val api = GoogleProvider(client)
        val build = api.javaClass.getDeclaredMethod(
            "buildCompletionRequestBody",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.Google::class.java,
        ).apply { isAccessible = true }
        val settings = ProviderSetting.Google(id = Uuid.parse("00000000-0000-4000-8000-000000000011"))
        val file = GoogleFileDataMetadata(fileUri = "https://example.invalid/files/doc", mimeType = "application/pdf")
        val signature = GoogleThoughtMetadata("signed-call", settings.thoughtSignatureOrigin())
        val messages = history(
            call.copy(metadata = signature.toMetadata()),
            attachment = UIMessagePart.Document("fixture.pdf", "fixture.pdf", "application/pdf", file.toMetadata()),
        )
        verify("generate-content", build.invoke(api, messages, params("gemini-3-pro-preview"), settings) as JsonObject)
    }

    @Test
    fun interactions() {
        val messages = history(
            UIMessagePart.Reasoning("check", metadata = GoogleInteractionsMetadata("signed-thought").toMetadata()),
            call.copy(metadata = GoogleInteractionsMetadata("signed-call").toMetadata()),
        )
        val body = InteractionsAPI(client).buildRequestBody(messages, params("gemini-3-pro-preview"), stream = true)
        verify("interactions", body)
    }

    @Test
    fun claude() {
        val api = ClaudeProvider(client)
        val build = api.javaClass.getDeclaredMethod(
            "buildMessageRequest",
            ProviderSetting.Claude::class.java,
            List::class.java,
            TextGenerationParams::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val messages = history(
            UIMessagePart.Reasoning("check", metadata = ClaudeReasoningMetadata("signed-thought").toMetadata()),
            call,
        )
        val settings = ProviderSetting.Claude(promptCaching = true)
        verify("claude", build.invoke(api, settings, messages, params("claude-sonnet-4-5"), true) as JsonObject)
    }
}
