package me.rerere.rikkahub.data.ai

import java.io.IOException
import kotlin.time.Duration.Companion.ZERO
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.agent.withRetry
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.SearchDefault
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.SearchMode
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.service.ConversationAction
import me.rerere.rikkahub.service.ToolEnvironment
import me.rerere.rikkahub.service.choose
import me.rerere.rikkahub.service.options
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRequestFactoryBindingTest {
    @Test
    fun `Claude pause_turn rechecks the live search and route binding before each follow-up`() = runTest {
        val a = Model("bound", searchDefault = SearchDefault.BUILT_IN)
        val b = Model("next", searchDefault = SearchDefault.OFF)
        val role = Assistant(chatModelId = a.id)
        val route = ProviderSetting.Claude(models = listOf(a, b), apiKey = "test")
        val settings = Settings(assistants = listOf(role), chatModelId = a.id, providers = listOf(route))
        val source = settings.newConversation(Uuid.random(), role.id, null)
        val target = settings.requireChatTarget(source)
        val scope = LocalTurnScope(settings, source)
        val options = source.options(settings, false, ToolEnvironment(), target)
        val switched = source.choose(settings, ConversationAction.Configure(b.id))
        val revoked = switched.choose(settings, ConversationAction.Search(false, false))
        val disabled = settings.copy(providers = listOf(route.copy(enabled = false)))

        for (stream in listOf(false, true)) {
            for ((next, chat) in listOf(settings to switched, settings to revoked, disabled to source)) {
                val bodies = mutableListOf<String>()
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    bodies += Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
                    val stop = if (bodies.size == 1) "pause_turn" else "end_turn"
                    val response = if (stream) """
                        |event: content_block_start
                        |data: {"index":0,"content_block":{"type":"text","text":""}}
                        |
                        |event: content_block_delta
                        |data: {"index":0,"delta":{"type":"text_delta","text":"answer"}}
                        |
                        |event: content_block_stop
                        |data: {"index":0}
                        |
                        |event: message_delta
                        |data: {"delta":{"stop_reason":"$stop"}}
                        |
                        |event: message_stop
                        |data: {}
                        |
                        |
                    """.trimMargin() else """{"content":[{"type":"text","text":"answer"}],"stop_reason":"$stop"}"""
                    val type = if (stream) "text/event-stream" else "application/json"
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(response.toResponseBody(type.toMediaType())).build()
                }.build()
                val manager = ProviderManager(client, null) { _, _ -> error("not an account") }
                val turn = ChatTurnContext(settings, target, source, null, scope, bindingIsCurrent = {
                    val (s, c) = if (bodies.isEmpty()) settings to source else next to chat
                    scope.requestCurrent(s, c, checkSearch = options.exposed.search != SearchMode.OFF)
                }, tools = emptyList(), options = options)
                val request = AgentRequest(manager.getProviderByType(target.setting), target.setting,
                    listOf(UIMessage.user("ask")), stream = stream, checkBinding = { check(turn.bindingIsCurrent()) { "revoked" } })
                val result = runCatching {
                    runAgent(request, object : AgentHooks {
                        override suspend fun prepareStep(messages: List<UIMessage>) = StepRequest(messages, turn.chatParams(turn.tools))
                    }).last()
                }
                if (chat === switched) {
                    assertTrue(result.getOrThrow() is AgentEvent.Finished)
                    assertEquals(2, bodies.size)
                    assertTrue("answer" in bodies.last())
                } else {
                    assertEquals("revoked", result.exceptionOrNull()?.message)
                    assertEquals(1, bodies.size)
                }
                assertTrue(bodies.all { "web_search_" in it && "\"model\":\"bound\"" in it })
            }
        }
    }

    @Test
    fun `idle compression compares detached models and the selected search mode separately`() {
        val model = Model(modelId = "search-model", tools = setOf(BuiltInTools.Search))
        val assistant = Assistant(chatModelId = model.id, enableWebSearch = true)
        val settings = Settings(
            assistantId = assistant.id, chatModelId = model.id,
            assistants = listOf(assistant),
            providers = listOf(ProviderSetting.OpenAI(models = listOf(model))),
        )
        val source = settings.newConversation(Uuid.random(), assistant.id, null)
            .choose(settings, ConversationAction.Search(web = true, builtIn = false))
        val target = settings.requireChatTarget(source)
        val scope = LocalTurnScope(settings, source)

        assertTrue(BuiltInTools.Search in model.tools)
        assertFalse(BuiltInTools.Search in target.model.tools)
        assertTrue(compressionBindingCurrent(scope, source, settings, source, target.model))
        val changed = source.choose(settings, ConversationAction.Search(web = false, builtIn = true))
        assertFalse(compressionBindingCurrent(scope, source, settings, changed, target.model))
    }

    @Test
    fun `compression retry stops after the session switches models while ordinary turn binding stays captured`() =
        runTest {
        val modelA = Model(modelId = "model-a")
        val modelB = Model(modelId = "model-b")
        val assistant = Assistant(chatModelId = modelA.id)
        val settings = Settings(
            assistantId = assistant.id, chatModelId = modelA.id,
            assistants = listOf(assistant),
            providers = listOf(ProviderSetting.OpenAI(models = listOf(modelA, modelB))),
        )
        val source = settings.newConversation(Uuid.random(), assistant.id, null)
        val scope = LocalTurnScope(settings, source)
        val target = settings.requireChatTarget(source)
        val switched = source.choose(settings, ConversationAction.Configure(modelB.id))

        assertTrue(scope.requestCurrent(settings, switched))
        assertFalse(compressionBindingCurrent(scope, source, settings, switched, target.model))

        var live = source
        var dispatched = 0
        val failure = runCatching {
            withRetry(RetryPolicy(maxRetries = 1, initialDelay = ZERO)) {
                check(compressionBindingCurrent(scope, source, settings, live, target.model)) {
                    "Compression authorization changed"
                }
                // This stands for the first request reaching the provider and failing on the network.
                dispatched++
                live = switched
                throw IOException("synthetic network disconnect")
            }
        }.exceptionOrNull()

        assertEquals("Compression authorization changed", failure?.message)
        assertEquals(1, dispatched)
    }
}
