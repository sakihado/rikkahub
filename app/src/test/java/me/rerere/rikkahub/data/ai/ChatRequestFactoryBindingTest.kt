package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.ai.context.ContextAction
import me.rerere.rikkahub.data.ai.context.ContextCommand
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextManager
import me.rerere.rikkahub.data.ai.context.ContextStateException
import me.rerere.rikkahub.data.ai.context.MaintenanceIntent
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import me.rerere.rikkahub.data.ai.context.MaintenanceOrigin
import me.rerere.rikkahub.data.ai.context.requireApproval
import me.rerere.rikkahub.data.ai.context.summarySource
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.CustomBody
import me.rerere.rikkahub.service.manualPlan
import me.rerere.rikkahub.service.preview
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
import me.rerere.ai.ui.UIMessagePart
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
    @Test fun `migration blocks old preset secrets then maintenance confirms the actual independent connection`() = runTest {
        fun header(value: String) = listOf(CustomHeader("X-Workspace", value))
        val wire = ProviderSetting.OpenAI(baseUrl = "https://independent.invalid/v1", apiKey = "unit", useResponseApi = false)
        val entry = Model("wire", providerOverwrite = wire, tools = setOf(BuiltInTools.Search))
        val owner = ProviderSetting.Claude(models = listOf(entry))
        val role = Assistant(name = "Original", systemPrompt = "private prompt", streamOutput = false,
            temperature = .42f, maxTokens = 777, customHeaders = header("one"),
            customBodies = listOf(CustomBody("frequency_penalty", JsonPrimitive(0.25))))
        val original = Settings(chatModelId = entry.id, assistants = listOf(role), providers = listOf(owner))
        val answer = UIMessage.assistant("evidence ".repeat(100))
        val pending = original.newConversation(Uuid.random(), role.id, null)
            .updateCurrentMessages(listOf(UIMessage.user("before"), answer, UIMessage.user("next")))
        val options = MaintenanceOptions(intent = MaintenanceIntent.HANDOFF)
        val blocked = pending.manualPlan(original.localTarget(pending), options, MaintenanceOrigin.USER).second
        val changed = original.copy(assistants = listOf(role.copy(customHeaders = header("two"))))
        val unavailable = pending.options(changed.localOptions(pending), true, ToolEnvironment())
        assertFalse(unavailable.canGenerate || unavailable.canCompress)
        assertTrue(unavailable.unavailable.any { "迁" in it })
        assertTrue(runCatching { changed.requireChatTarget(pending) }.isFailure)
        assertTrue(runCatching { changed.compressionInputs(pending).compressionContext(pending) { error("no dispatch") } }.isFailure)

        fun migrated(value: String) = original.copy(assistants = listOf(role.copy(customHeaders = emptyList())),
            providers = listOf(owner.copy(models = listOf(entry.copy(customHeaders = header(value))))))
        val cleaned = migrated("one")
        assertFalse(pending.options(cleaned.localOptions(pending), true, ToolEnvironment()).canGenerate)
        val chat = pending.preview(cleaned, role.id).commit(cleaned, pending)
        var live = cleaned.copy(assistants = emptyList())
        val first = live.compressionInputs(chat)
        val preview = chat.manualPlan(first.resources.target, options, MaintenanceOrigin.USER).second
        assertTrue(preview.requiresModel)
        assertTrue(runCatching { preview.requireApproval(options, blocked.version, true) }.isFailure)
        val before = first.compressionContext(chat) { live.liveTurn(chat, checkNotNull(chat.config), compression = true) }
        val requests = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("independent.invalid", request.url.host)
            assertEquals("two", request.header("X-Workspace"))
            requests += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val reply = """{"choices":[{"message":{"role":"assistant","content":"summary"},"finish_reason":"stop"}]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(reply.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val manager = ProviderManager(client, null) { _, _ -> error("not an account") }
        live = migrated("two").copy(assistants = emptyList())
        val inputs = live.compressionInputs(chat)
        val (plan, confirmed) = chat.manualPlan(inputs.resources.target, options, MaintenanceOrigin.DEBUG)
        val stale = runCatching { confirmed.requireApproval(options, preview.version, true) }.exceptionOrNull()
        assertEquals("STALE_MAINTENANCE", (stale as ContextStateException).errorCode)
        assertFalse(before.target.source.sameTarget(checkNotNull(live.selectedSource(chat))))
        assertTrue(runCatching { before.dispatchCompression(chat.currentMessages, "test") {
            manager.getProviderByType(before.providerSetting)
        } }.isFailure)
        assertTrue(requests.isEmpty())
        confirmed.requireApproval(options, confirmed.version, true)
        val turn = inputs.compressionContext(chat) { live.liveTurn(chat, checkNotNull(chat.config), compression = true) }
        suspend fun send(messages: List<UIMessage>, prompt: String) = turn.dispatchCompression(messages, prompt) {
            manager.getProviderByType(turn.providerSetting)
        }.message.toText()
        val history = ContextHistory(chat)
        ContextManager(turn.providerSetting, manualModel = turn.model, manualParams = turn.scope.binding.params(), meter = AppRequestMeter) { projection, prompt ->
            send(projection.render(), buildCompressPrompt(prompt))
        }.applyManual(plan, System.nanoTime())
        val (single, prompt) = history.summarySource(ContextCommand(answer.id,
            checkNotNull(history.statusFor(answer.id)).version, ContextAction.PREVIEW))
        assertEquals("summary", send(single, prompt))
        assertEquals(2, requests.size)
        for (body in requests) {
            val json = Json.parseToJsonElement(body).jsonObject
            assertEquals("\"wire\"", json.getValue("model").toString())
            assertEquals("0.42", json.getValue("temperature").toString())
            assertEquals("0.25", json.getValue("frequency_penalty").toString())
            assertTrue("evidence" in body)
            assertFalse("tools" in json || "private prompt" in body)
        }
    }

    @Test fun `idle handoff sends authorized evidence only and rechecks it at dispatch`() = runTest {
        for (global in listOf(false, true)) checkHandoff(global)
    }

    private suspend fun checkHandoff(global: Boolean) {
        val model = Model("summary")
        val route = ProviderSetting.OpenAI(apiKey = "test", models = listOf(model), useResponseApi = false)
        val preset = Assistant(enableMemory = true, useGlobalMemory = global, enableRecentChatsReference = true, streamOutput = false)
        val initial = Settings(chatModelId = model.id, providers = listOf(route), assistants = listOf(preset))
        val draft = initial.newConversation(Uuid.random(), preset.id, null)
        val prior = UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Tool("memory", "memory_read", """{"path":"memory argument"}""",
                listOf(UIMessagePart.Text("retained material")), materialSource = initial.dataAccess(draft).memorySource),
            UIMessagePart.Tool("unknown", "memory_list", "{}", listOf(UIMessagePart.Text("unproven material"))),
            UIMessagePart.Tool("search", "conversation_search", "{}", listOf(UIMessagePart.Text("restricted material"))),
        ))
        val chat = draft.updateCurrentMessages(listOf(UIMessage.user("first"), prior, UIMessage.user("next")))
        var live = initial
        fun turn() = live.compressionInputs(chat).compressionContext(chat) {
            live.liveTurn(chat, checkNotNull(chat.config), compression = true)
        }
        val bodies = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            bodies += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val reply = """{"choices":[{"message":{"role":"assistant","content":"summary"},"finish_reason":"stop"}]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(reply.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val manager = ProviderManager(client, null) { _, _ -> error("not an account") }
        suspend fun send(bound: ChatTurnContext) = bound.dispatchCompression(chat.currentMessages, "summarize") {
            manager.getProviderByType(bound.providerSetting)
        }
        val old = turn()
        send(old)
        live = initial.copy(assistants = listOf(preset.copy(enableRecentChatsReference = false)))
        assertTrue(runCatching { send(old) }.isFailure)
        send(turn())
        live = initial.copy(assistants = listOf(preset.copy(useGlobalMemory = !global)))
        assertTrue(runCatching { send(old) }.isFailure)
        send(turn())
        assertEquals(3, bodies.size)
        for (marker in listOf("memory argument", "retained material")) {
            assertEquals(listOf(true, true, false), bodies.map { marker in it })
        }
        assertEquals(listOf(true, false, true), bodies.map { "restricted material" in it })
        assertTrue(bodies.none { "unproven material" in it })
        assertEquals(prior, chat.currentMessages[1])
    }

    @Test
    fun `Claude pause_turn rechecks the live search and route binding before each follow-up`() = runTest {
        val a = Model("bound", searchDefault = SearchDefault.BUILT_IN)
        val b = Model("next", searchDefault = SearchDefault.OFF)
        val role = Assistant(chatModelId = a.id)
        val route = ProviderSetting.Claude(models = listOf(a, b), apiKey = "test")
        val settings = Settings(assistants = listOf(role), chatModelId = a.id, providers = listOf(route))
        val source = settings.newConversation(Uuid.random(), role.id, null)
        val target = settings.requireChatTarget(source)
        val scope = LocalTurnScope(settings.localResources(source), source)
        val options = source.options(settings.localOptions(source), false, ToolEnvironment())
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
                val turn = ChatTurnContext(settings.retryPolicy(), source, null, scope, bindingIsCurrent = {
                    val (s, c) = if (bodies.isEmpty()) settings to source else next to chat
                    scope.requestCurrent(s.localResources(c, scope.choices), c, checkSearch = options.exposed.search != SearchMode.OFF)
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
        val scope = LocalTurnScope(settings.localResources(source), source)

        assertTrue(BuiltInTools.Search in model.tools)
        assertFalse(BuiltInTools.Search in target.model.tools)
        assertTrue(compressionBindingCurrent(scope, source, settings.localResources(source), source))
        val changed = source.choose(settings, ConversationAction.Search(web = false, builtIn = true))
        assertFalse(compressionBindingCurrent(scope, source, settings.localResources(source), changed))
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
        val scope = LocalTurnScope(settings.localResources(source), source)
        val target = settings.requireChatTarget(source)
        val switched = source.choose(settings, ConversationAction.Configure(modelB.id))

        assertTrue(scope.requestCurrent(settings.localResources(source), switched))
        assertFalse(compressionBindingCurrent(scope, source, settings.localResources(source), switched))

        var live = source
        var dispatched = 0
        val failure = runCatching {
            withRetry(RetryPolicy(maxRetries = 1, initialDelay = ZERO)) {
                check(compressionBindingCurrent(scope, source, settings.localResources(source), live)) {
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
