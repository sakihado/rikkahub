package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderProtocol
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.requestProtocol
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.newConversation
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class LocalExecutionTargetTest {
    @Test
    fun `model override selects its endpoint and protocol for tool request and next-step replay`() {
        val modelId = Uuid.parse("00000000-0000-4000-8000-000000000101")
        val owner = ProviderSetting.OpenAI(
            id = Uuid.parse("00000000-0000-4000-8000-000000000102"),
            name = "Parent",
            apiKey = "parent-key",
            baseUrl = "https://parent.example/v1",
            useResponseApi = true,
            models = listOf(
                Model(
                    id = modelId,
                    modelId = "wire-model",
                    abilities = listOf(ModelAbility.TOOL),
                    providerOverwrite = ProviderSetting.OpenAI(
                        id = Uuid.parse("00000000-0000-4000-8000-000000000103"),
                        name = "Per-model route",
                        apiKey = "override-key",
                        baseUrl = "https://model-route.example/v7",
                        chatCompletionsPath = "/custom/chat",
                        useResponseApi = false,
                        models = listOf(Model(modelId = "legacy-nested-entry")),
                    ),
                ),
            ),
        )
        val assistant = Assistant(
            id = Uuid.parse("00000000-0000-4000-8000-000000000104"),
            chatModelId = modelId,
            streamOutput = false,
        )
        val settings = Settings(assistantId = assistant.id, assistants = listOf(assistant), providers = listOf(owner))
        val conversation = settings.newConversation(Uuid.random(), assistant.id, null)
        val target = checkNotNull(settings.localTarget(conversation, stream = false))
        val route = target.setting as ProviderSetting.OpenAI
        assertEquals("wire-model", target.model.modelId)
        assertTrue(target.model.abilities.contains(ModelAbility.TOOL))
        assertTrue(route.models.isEmpty())
        assertEquals("https://model-route.example/v7", route.baseUrl)
        assertEquals("override-key", route.apiKey)
        assertEquals(ProviderProtocol.OPENAI_RESPONSES, owner.requestProtocol())
        assertEquals(ProviderProtocol.OPENAI_CHAT_COMPLETIONS, target.capabilities.protocol)
        assertEquals("https://model-route.example/v7/custom/chat", route.baseUrl + route.chatCompletionsPath)

        val lookup = Tool(
            name = "lookup",
            description = "Look up an item",
            parameters = { InputSchema.Obj(properties = JsonObject(emptyMap())) },
            execute = { error("Building request history must never execute a tool") },
        )
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val build = api.javaClass.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val params = TextGenerationParams(model = target.model, tools = listOf(lookup))
        val firstBody = build.invoke(
            api,
            listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("look up the item")))),
            params,
            route,
            false,
        ) as JsonObject
        val secondBody = build.invoke(
            api,
            listOf(
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("look up the item"))),
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(
                            toolCallId = "call-1",
                            toolName = "lookup",
                            input = "{}",
                            output = listOf(UIMessagePart.Text("found it")),
                        ),
                    ),
                ),
            ),
            params,
            route,
            false,
        ) as JsonObject

        assertTrue("tools" in firstBody)
        assertTrue(secondBody.toString().contains("call-1"))
        assertTrue(secondBody.toString().contains("found it"))
    }
}
