package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.service.SettingsCatalog
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.ReasoningCatalog
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderProtocol
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.QuotaQuery
import me.rerere.ai.provider.SearchDefault
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.provider.executionSource
import me.rerere.ai.provider.requestPath
import me.rerere.ai.provider.requestProtocol
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ResumeTarget
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.prepareForResume
import me.rerere.rikkahub.data.ai.context.LocalTurnScope
import me.rerere.rikkahub.data.ai.context.fingerprint
import me.rerere.rikkahub.data.ai.context.measure
import me.rerere.rikkahub.data.ai.tools.searchTools
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.SearchMode
import me.rerere.rikkahub.data.model.newConversation
import me.rerere.rikkahub.service.Choice
import me.rerere.rikkahub.service.ConversationAction
import me.rerere.rikkahub.service.ToolEnvironment
import me.rerere.rikkahub.service.choose
import me.rerere.rikkahub.service.options
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.webOptions
import me.rerere.search.SearchServiceOptions
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalExecutionTargetTest {
    @Test
    fun `directory hints belong to the account and never invalidate a frozen request`() {
        val account = ProviderSetting.ChatGPT()
        val catalog = ReasoningCatalog("same", account.id, listOf("low", "high"))
        val saved = JsonInstant.encodeToString(Model("same", reasoningCatalog = catalog))
        val restored = JsonInstant.decodeFromString<Model>(saved)
        assertEquals(catalog, restored.reasoningCatalog)
        val target = LocalExecutionTarget(restored, account, false)
        val legacy = JsonInstant.encodeToString(target.model)
        assertFalse("reasoningCatalog" in legacy)
        assertNull(JsonInstant.decodeFromString<Model>(legacy).reasoningCatalog)
        assertEquals(catalog.efforts, target.capabilities.declaredEfforts)
        assertNull(target.copy(setting = ProviderSetting.ChatGPT()).capabilities.declaredEfforts)
        assertNull(target.copy(setting = ProviderSetting.OpenAI()).capabilities.declaredEfforts)
        assertNull(target.copy(model = target.model.copy(modelId = "other", reasoningCatalog = catalog)).capabilities.declaredEfforts)
        val refreshed = target.copy(model = target.model.copy(reasoningCatalog = catalog.copy(efforts = emptyList())))
        assertEquals(emptyList<String>(), refreshed.capabilities.declaredEfforts)
        assertEquals(target.requestKey, refreshed.requestKey)
        assertEquals(target.model, refreshed.model)
        assertEquals(catalog.efforts, target.capabilities.declaredEfforts)
    }

    @Test
    fun `switching the next model preserves intent and cannot change an already bound request`() = kotlinx.coroutines.test.runTest {
        val a = Model("same", abilities = listOf(ModelAbility.REASONING))
        val b = a.copy(id = Uuid.random(), providerOverwrite = ProviderSetting.OpenAI(
            baseUrl = "https://ark.cn-beijing.volces.com/v1", apiKey = "test"))
        val role = Assistant(chatModelId = a.id)
        val owner = ProviderSetting.OpenAI(apiKey = "test", models = listOf(a, b), baseUrl = "https://example.test/v1")
        val settings = Settings(assistants = listOf(role), providers = listOf(owner), chatModelId = a.id)
        val first = settings.newConversation(Uuid.random(), role.id, null)
            .choose(SettingsCatalog(settings), ConversationAction.Configure(reasoning = ReasoningLevel.MAX))
        fun options(chat: Conversation) = checkNotNull(chat.options(settings.localOptions(chat), true, ToolEnvironment()).reasoning)
        val bound = LocalTurnScope(settings.localResources(first), first).binding
        val next = first.choose(SettingsCatalog(settings), ConversationAction.Configure(b.id))
        val before = options(first)
        val after = options(next)
        assertEquals(ReasoningLevel.MAX, after.selected)
        assertEquals(2, after.distinctChoices.size)
        assertEquals(ReasoningLevel.MAX, options(next.choose(SettingsCatalog(settings), ConversationAction.Configure(a.id))).selected)
        val changed = next.choose(SettingsCatalog(settings), ConversationAction.Configure(reasoning = ReasoningLevel.HIGH))
        assertEquals(ReasoningLevel.HIGH, options(changed.choose(SettingsCatalog(settings), ConversationAction.Configure(a.id))).selected)
        val wires = mutableListOf<Pair<String, kotlinx.serialization.json.JsonObject>>()
        val provider = OpenAIProvider(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            wires += request.url.host to Json.parseToJsonElement(body).jsonObject
            val response = """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody("application/json".toMediaType())).build()
        }.build())
        for (turn in listOf(bound, LocalTurnScope(settings.localResources(next), next).binding)) {
            provider.generateText(turn.target.setting as ProviderSetting.OpenAI, listOf(UIMessage.user("go")), turn.params())
        }
        assertEquals(listOf("example.test", "ark.cn-beijing.volces.com"), wires.map { it.first })
        val classic = wires.first().second
        val toggle = wires.last().second
        assertEquals("max", classic.getValue("reasoning_effort").jsonPrimitive.content)
        assertEquals(mapOf("reasoning_effort" to "max"), before.requested.fields)
        assertTrue("reasoning_effort" !in toggle)
        assertEquals(mapOf("thinking.type" to toggle.getValue("thinking").jsonObject.getValue("type").jsonPrimitive.content),
            after.requested.fields)
    }

    @Test
    fun `a session with no catalog projects budget omission and a recursive override before Google dispatch`() = kotlinx.coroutines.test.runTest {
        val bodies = mutableListOf<kotlinx.serialization.json.JsonObject>()
        val provider = me.rerere.ai.provider.providers.google.GoogleProvider(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            bodies += Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
            val reply = """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(reply.toResponseBody("application/json".toMediaType())).build()
        }.build())
        val model = Model("gemini-2.5-flash", abilities = listOf(ModelAbility.REASONING))
        val role = Assistant(chatModelId = model.id)
        val owner = ProviderSetting.Google(apiKey = "test", useInteractionsApi = false, models = listOf(model))
        val base = Settings(assistants = listOf(role), providers = listOf(owner), chatModelId = model.id)
        val chat = base.newConversation(Uuid.random(), role.id, null)
        for ((level, expected) in listOf(ReasoningLevel.AUTO to null, ReasoningLevel.HIGH to "8000", ReasoningLevel.LOW to "321")) {
            val overrides = listOf(CustomBody("generationConfig", Json.parseToJsonElement("""{"thinkingConfig":{"thinkingBudget":321}}""")))
            val settings = if (level == ReasoningLevel.LOW) base.copy(providers = listOf(
                owner.copy(models = listOf(model.copy(customBodies = overrides))),
            )) else base
            val selected = chat.choose(SettingsCatalog(settings), ConversationAction.Configure(reasoning = level))
            val count = bodies.size
            val plan = checkNotNull(selected.options(settings.localOptions(selected), true, ToolEnvironment()).reasoning)
            assertNull(plan.declaredEfforts)
            assertEquals(count, bodies.size)
            assertEquals(expected, plan.requested.fields["generationConfig.thinkingConfig.thinkingBudget"])
            assertEquals(level == ReasoningLevel.LOW, plan.requested.overridden)
            val turn = settings.localResources(selected).bind(selected)
            provider.generateText(turn.target.setting as ProviderSetting.Google, listOf(UIMessage.user("go")), turn.params())
            val config = bodies.last().getValue("generationConfig").jsonObject.getValue("thinkingConfig").jsonObject
            assertEquals(expected, config["thinkingBudget"]?.jsonPrimitive?.content)
            assertEquals(count + 1, bodies.size)
        }
    }

    @Test
    fun `restricted override changes the actual route but not the stored protocol or existing Responses binding`() = kotlinx.coroutines.test.runTest {
        val saved = ProviderSetting.OpenAI(
            baseUrl = "https://example.test/v1", apiKey = "sample-key", useResponseApi = false,
            chatCompletionsPath = "/classic", responsesPath = "/custom-responses", includeHistoryReasoning = true,
        )
        val model = Model("same", abilities = listOf(ModelAbility.REASONING), customBodies = listOf(
            CustomBody("reasoning", Json.parseToJsonElement("""{"effort":"low"}""")),
            CustomBody("store", JsonPrimitive(true)), CustomBody("temperature", JsonPrimitive(0.7)),
            CustomBody("tools", Json.parseToJsonElement("""[{"type":"web_search"}]""")),
            CustomBody("model", JsonPrimitive("wrong-target")), CustomBody("stream", JsonPrimitive(true)),
            CustomBody("seed", JsonPrimitive(42)),
        ))
        val owner = ProviderSetting.OpenAI()
        val assistant = Assistant(chatModelId = model.id, temperature = 0.6f, maxTokens = 300)
        fun settings(route: ProviderSetting.OpenAI) = Settings(assistants = listOf(assistant), chatModelId = model.id,
            providers = listOf(owner.copy(models = listOf(model.copy(providerOverwrite = route)))))
        val chat = settings(saved).newConversation(Uuid.random(), assistant.id, null)
        val restricted = JsonInstant.decodeFromString<ProviderSetting.OpenAI>(
            JsonInstant.encodeToString(saved.copy(restrictedResponses = true)),
        )
        val original = LocalTurnScope(settings(saved).localResources(chat), chat)
        val active = settings(restricted)
        assertFalse(original.requestCurrent(active.localResources(chat), chat))
        assertFalse(LocalTurnScope(settings(saved.copy(useResponseApi = true)).localResources(chat), chat).requestCurrent(active.localResources(chat), chat))
        assertTrue(LocalTurnScope(settings(saved.copy(useResponseApi = true, clientCompat = me.rerere.ai.provider.ClientCompatProfile.CODEX)).localResources(chat), chat).requestCurrent(active.localResources(chat), chat))
        assertFalse(LocalTurnScope(active.localResources(chat), chat).requestCurrent(settings(restricted.copy(responsesPath = "/changed")).localResources(chat), chat))
        assertTrue(LocalTurnScope(active.localResources(chat), chat).requestCurrent(settings(restricted.copy(chatCompletionsPath = "/unused")).localResources(chat), chat))
        assertFalse(restricted.useResponseApi)
        assertEquals("/custom-responses", restricted.requestPath)
        assertTrue(chat.options(active.localOptions(chat), true, ToolEnvironment()).supportsBuiltInSearch)

        val requests = mutableListOf<Pair<String, String>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals("Bearer sample-key", req.header("Authorization"))
            if (req.url.encodedPath.endsWith("classic")) {
                assertNull(req.header("originator"))
            } else {
                assertEquals("codex_cli_rs", req.header("originator"))
            }
            requests += req.url.toString() to Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            val response = if (req.url.encodedPath.endsWith("classic")) {
                """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
            } else """{"id":"ok","model":"same","output":[]}"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val manager = ProviderManager(client, null) { _, _ -> error("API keys never acquire account credentials") }
        suspend fun send(s: Settings) {
            val target = s.requireChatTarget(chat)
            val turn = ChatTurnContext(s.retryPolicy(), chat, null, LocalTurnScope(s.localResources(chat), chat), { true }, emptyList(),
                chat.options(s.localOptions(chat), true, ToolEnvironment()), meter = AppRequestMeter)
            manager.getProviderByType(target.setting).generateText(target.setting, listOf(UIMessage.user("go")), turn.chatParams(turn.tools))
        }
        val plan = checkNotNull(chat.options(active.localOptions(chat), true, ToolEnvironment()).reasoning)
        assertTrue(plan.requested.protected)
        assertTrue(requests.isEmpty())
        send(active)
        val restored = restricted.copy(restrictedResponses = false)
        assertEquals(saved, restored)
        assertEquals("/classic", restored.requestPath)
        send(settings(restored))
        assertEquals(listOf("https://example.test/v1/custom-responses", "https://example.test/v1/classic"), requests.map { it.first })
        val body = Json.parseToJsonElement(requests.first().second).jsonObject
        assertEquals(plan.requested.fields["reasoning.effort"], body["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content)
        assertEquals("false", body.getValue("store").toString())
        assertEquals("false", body.getValue("stream").toString())
        assertEquals("same", body.getValue("model").jsonPrimitive.content)
        assertEquals("42", body.getValue("seed").toString())
        assertTrue("input" in body && "tools" !in body && "temperature" !in body && "max_output_tokens" !in body)
        val classic = Json.parseToJsonElement(requests.last().second).jsonObject
        assertTrue("messages" in classic && "tools" !in classic)
        assertEquals("0.7", classic.getValue("temperature").toString())
    }

    @Test
    fun `same-name model switches apply defaults to external tools and the outgoing Responses request`() = kotlinx.coroutines.test.runTest {
        val a = JsonInstant.decodeFromString<Model>("""{"modelId":"same","abilities":["TOOL"],"tools":[{"type":"search"}]}""")
        val b = Model("same", abilities = a.abilities, searchDefault = SearchDefault.OFF)
        val owner = ProviderSetting.OpenAI(apiKey = "test", models = listOf(a, b), useResponseApi = true)
        val role = Assistant(chatModelId = a.id, enableWebSearch = true)
        val service = SearchServiceOptions.BingLocalOptions()
        val s = Settings(assistants = listOf(role), chatModelId = a.id, providers = listOf(owner),
            searchServices = listOf(SearchServiceOptions.TavilyOptions(), service))
        var body = ""
        val provider = OpenAIProvider(OkHttpClient.Builder().addInterceptor { chain ->
            body = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"id":"ok","model":"same","output":[]}""".toResponseBody("application/json".toMediaType())).build()
        }.build())
        suspend fun checkTurn(chat: Conversation, expected: SearchMode) {
            val target = s.requireChatTarget(chat)
            val options = chat.options(s.localOptions(chat), true, ToolEnvironment())
            assertEquals(expected, options.exposed.search)
            val web = options.webOptions()
            assertEquals(expected == SearchMode.BUILT_IN, web.builtInSearch)
            assertEquals(expected == SearchMode.EXTERNAL, web.externalSearch)
            val tools = options.searchTools(s.localResources(chat)).toList()
            assertEquals(web.externalSearch, tools.any { it.name == "search_web" })
            val turn = ChatTurnContext(s.retryPolicy(), chat, null, LocalTurnScope(s.localResources(chat), chat), { true }, tools, options, meter = AppRequestMeter)
            provider.generateText(target.setting as ProviderSetting.OpenAI, listOf(UIMessage.user("test")), turn.chatParams(tools))
            assertEquals(web.builtInSearch, "\"web_search\"" in body)
            assertEquals(web.externalSearch, "\"search_web\"" in body)
        }
        val initial = s.newConversation(Uuid.random(), role.id, null)
        checkTurn(initial, SearchMode.BUILT_IN)
        val manual = initial.choose(SettingsCatalog(s), ConversationAction.Configure(web = true, searchService = service.id))
        checkTurn(manual, SearchMode.EXTERNAL)
        val same = manual.choose(SettingsCatalog(s), ConversationAction.Configure(a.id))
        checkTurn(same, SearchMode.EXTERNAL)
        val scope = LocalTurnScope(s.localResources(same), same)
        val off = same.choose(SettingsCatalog(s), ConversationAction.Configure(b.id))
        checkTurn(off, SearchMode.OFF)
        val back = off.choose(SettingsCatalog(s), Choice.Restore(Choice.Field.MODEL))
        assertEquals(service.id, back.config?.searchService)
        checkTurn(back, SearchMode.BUILT_IN)
        assertTrue(scope.searchCurrent(s.localResources(chat = same), off) && scope.searchCurrent(s.localResources(chat = same), back))
        assertTrue(scope.searchCurrent(s.localResources(chat = same), off.choose(SettingsCatalog(s), ConversationAction.Search(true, false))))
        val revoked = off.choose(SettingsCatalog(s), ConversationAction.Search(false, false))
        assertFalse(scope.searchCurrent(s.localResources(chat = same), revoked))
        assertFalse(scope.searchCurrent(s.localResources(chat = same), revoked.choose(SettingsCatalog(s), ConversationAction.Configure(a.id))))
        assertFalse(scope.searchCurrent(s.copy(searchServices = emptyList()).localResources(same), same))
        assertFalse(LocalTurnScope(s.localResources(back), back).searchCurrent(s.localResources(back), back.choose(SettingsCatalog(s), ConversationAction.Search(null, false))))
    }

    @Test
    fun `resolved override is detached and real provider dispatch follows it through tool replay`() = kotlinx.coroutines.test.runTest {
        val modelId = Uuid.parse("00000000-0000-4000-8000-000000000101")
        val parent = ProviderSetting.OpenAI(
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
        val settings = Settings(assistantId = assistant.id, assistants = listOf(assistant), chatModelId = modelId, providers = listOf(parent))
        val conversation = settings.newConversation(Uuid.random(), assistant.id, null)
        val target = checkNotNull(settings.localTarget(conversation, stream = false))
        val route = target.setting as ProviderSetting.OpenAI

        assertEquals("wire-model", target.model.modelId)
        assertTrue(target.model.abilities.contains(ModelAbility.TOOL))
        assertNull(target.model.providerOverwrite)
        assertTrue(route.models.isEmpty())
        assertEquals("https://model-route.example/v7", route.baseUrl)
        assertEquals("override-key", route.apiKey)
        assertEquals(ProviderProtocol.OPENAI_RESPONSES, parent.requestProtocol())
        assertEquals(ProviderProtocol.OPENAI_CHAT_COMPLETIONS, target.capabilities.protocol)

        // A resolved target does not retain either stored mutable connection object.
        parent.baseUrl = "https://changed-parent.example/v1"
        val storedOverride = parent.models.single().providerOverwrite as ProviderSetting.OpenAI
        storedOverride.baseUrl = "https://changed-model.example/v1"
        assertEquals("https://model-route.example/v7", route.baseUrl)

        val urls = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        val responses = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            urls += request.url.toString()
            val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
            bodies += body
            val responseBody = when (responses.getAndIncrement()) {
                0 -> """{"id":"step-1","model":"wire-model","choices":[{"index":0,"message":{"role":"assistant","content":null,"reasoning_content":"private-step","tool_calls":[{"id":"call-1","type":"function","function":{"name":"lookup","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
                1 -> """{"id":"step-2","model":"wire-model","choices":[{"index":0,"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}]}"""
                2, 3, 4 -> """{"choices":[{"message":{"role":"assistant","content":"next"},"finish_reason":"stop"}]}"""
                else -> error("Unexpected provider request")
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(responseBody.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val manager = ProviderManager(client, null) { _, _ -> error("not an account") }
        val dispatchedProvider = manager.getProviderByType<ProviderSetting>(target.setting)
        var toolRuns = 0
        val lookup = Tool(
            name = "lookup",
            description = "Look up an item",
            parameters = { InputSchema.Obj(properties = kotlinx.serialization.json.JsonObject(emptyMap())) },
            execute = {
                toolRuns++
                listOf(UIMessagePart.Text("lookup-result"))
            },
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) = StepRequest(
                messages = messages,
                params = TextGenerationParams(model = target.model, tools = listOf(lookup)),
            ).measure(route, meter = AppRequestMeter).step
        }
        val user = UIMessage.user("look up the item")
        val finished = runAgent(
            AgentRequest(
                provider = dispatchedProvider,
                providerSetting = target.setting,
                messages = listOf(user),
                tools = listOf(lookup),
                stream = false,
            ),
            hooks,
        ).toList().filterIsInstance<AgentEvent.Finished>().single()

        assertEquals("done", finished.message.toText())
        val segment = finished.message.executionSegments.single()
        assertEquals(0, segment.start)
        assertEquals(finished.message.parts.size, segment.endExclusive)
        assertEquals(route.id, segment.source.providerId)
        assertEquals("Per-model route", segment.source.providerName)
        assertEquals("openai_chat_completions", segment.source.protocol)
        assertEquals(modelId, segment.source.modelId)
        assertEquals(1, toolRuns)
        assertEquals(2, urls.size)
        assertEquals("https://model-route.example/v7/custom/chat", urls[0])
        assertEquals("https://model-route.example/v7/custom/chat", urls[1])
        assertFalse(urls.any { it.startsWith("https://parent.example") })
        assertTrue(bodies[0].contains("\"tools\""))
        val secondMessages = Json.parseToJsonElement(bodies[1]).jsonObject.getValue("messages").jsonArray
        assertTrue(secondMessages.toString().contains("call-1"))
        assertTrue(secondMessages.toString().contains("lookup-result"))
        assertTrue("private-step" in bodies[1])
        val saved = JsonInstant.encodeToString(finished.message)
        val old = JsonInstant.decodeFromString<UIMessage>(saved)
        assertEquals(user.id, segment.userAnchor)
        val history = mutableListOf(user, old)
        val other = route.copy(apiKey = "different-key")
        for (destination in listOf(other, other, route)) {
            history += UIMessage.user("next")
            val step = StepRequest(history.toList(), TextGenerationParams(target.model)).measure(destination, meter = AppRequestMeter).step
            val response = manager.getProviderByType(destination).generateText(destination, step.messages, step.params)
            assertEquals(destination == route, "private-step" in bodies.last())
            assertTrue("lookup-result" in bodies.last() && "call-1" in bodies.last())
            history += response.message
        }
        assertEquals(1, toolRuns)
        assertEquals(saved, JsonInstant.encodeToString(old))
    }

    @Test
    fun `a reopened approval with the legacy route digest still executes the same local tool once`() = kotlinx.coroutines.test.runTest {
        val modelId = Uuid.parse("00000000-0000-4000-8000-000000000121")
        val assistant = Assistant(id = Uuid.parse("00000000-0000-4000-8000-000000000122"), chatModelId = modelId)
        val model = Model(id = modelId, modelId = "legacy-model", providerOverwrite = ProviderSetting.OpenAI(
            id = Uuid.parse("00000000-0000-4000-8000-000000000123"),
            apiKey = "legacy-key",
            baseUrl = "https://legacy.example/v1",
            useResponseApi = true,
        ))
        val owner = ProviderSetting.OpenAI(
            id = Uuid.parse("00000000-0000-4000-8000-000000000124"),
            models = listOf(model),
            useResponseApi = false,
        )
        val settings = Settings(assistantId = assistant.id, assistants = listOf(assistant), chatModelId = modelId, providers = listOf(owner))
        val conversation = settings.newConversation(Uuid.parse("00000000-0000-4000-8000-000000000125"), assistant.id, null)
        val scope = LocalTurnScope(settings.localResources(conversation), conversation)
        val target = checkNotNull(settings.localTarget(conversation, stream = false))

        // This encodes the pre-R1 persisted boolean representation independently of routeKey().
        val legacyRoute = legacyOpenAiRouteKey(target.setting as ProviderSetting.OpenAI, target.model)
        val legacyBinding = fingerprint(JsonInstant.encodeToString(listOf(
            "call-v2", conversation.id.toString(), assistant.id.toString(), scope.choices.modelId?.toString(),
            legacyRoute, JsonInstant.encodeToString(assistant.customHeaders), "lookup", null as String?,
        )))
        assertEquals(legacyRoute, target.routeKey())
        assertEquals(legacyBinding, scope.toolBinding("lookup"))

        val googleModel = Model(
            id = Uuid.parse("00000000-0000-4000-8000-000000000126"),
            modelId = "legacy-google-model",
        )
        val googleSetting = ProviderSetting.Google(
            id = Uuid.parse("00000000-0000-4000-8000-000000000127"),
            useInteractionsApi = true,
            models = listOf(googleModel),
        )
        val googleTarget = checkNotNull(Settings(providers = listOf(googleSetting)).targetFor(googleModel))
        assertEquals(ProviderProtocol.GOOGLE_INTERACTIONS, googleTarget.capabilities.protocol)
        assertEquals(legacyGoogleRouteKey(googleTarget.setting as ProviderSetting.Google, googleTarget.model), googleTarget.routeKey())

        val vertex = googleSetting.copy(vertexAI = true, useServiceAccount = false)
        val fallback = LocalExecutionTarget(googleModel, vertex, false)
        assertEquals(ProviderProtocol.GOOGLE_GENERATE_CONTENT, fallback.capabilities.protocol)
        assertEquals(legacyGoogleRouteKey(vertex, googleModel), fallback.routeKey())
        val gateway = googleSetting.copy(gatewayCompatibility = true)
        assertFalse(googleTarget.routeKey() == googleTarget.copy(setting = gateway).routeKey())

        val savedPending = UIMessagePart.Tool(
            toolCallId = "saved-call",
            toolName = "lookup",
            input = "{}",
            approvalState = ToolApprovalState.Pending,
            executionScope = legacyBinding,
        )
        val reopenedPending = JsonInstant.decodeFromString<UIMessagePart.Tool>(JsonInstant.encodeToString<UIMessagePart>(savedPending))
        var executions = 0
        val lookup = Tool(
            name = "lookup",
            description = "Read one item",
            executionScope = legacyBinding,
            execute = { executions++; listOf(UIMessagePart.Text("read once")) },
        )
        val provider = OpenAIProvider(OkHttpClient.Builder().addInterceptor { error("Approval recovery must not make an unexpected provider call") }.build())
        @Suppress("UNCHECKED_CAST")
        val dispatchedProvider = provider as Provider<ProviderSetting>
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) = error("Tool continuation should pause first")
            override suspend fun shouldPause(message: UIMessage) = true
        }
        fun request(message: UIMessage, tool: Tool) = AgentRequest(
            provider = dispatchedProvider,
            providerSetting = target.setting,
            messages = listOf(message),
            tools = listOf(tool),
            stream = false,
        )

        val reopenedReply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(reopenedPending))
        val waiting = runAgent(request(reopenedReply, lookup), hooks).toList()
            .filterIsInstance<AgentEvent.Finished>().single()
        assertEquals(AgentFinishReason.AwaitingApproval(setOf("saved-call")), waiting.reason)
        assertEquals(0, executions)

        // The decision is made after readback, then persisted and read once more before dispatch.
        val approved = waiting.message.getTools().single().copy(approvalState = ToolApprovalState.Approved)
        val reopenedApproved = JsonInstant.decodeFromString<UIMessagePart.Tool>(JsonInstant.encodeToString<UIMessagePart>(approved))
        val stopped = waiting.message.copy(parts = listOf(reopenedApproved), committedPartCount = 1,
            stopReason = AssistantStopReason.ERROR)
        val approvedReply = checkNotNull(stopped.prepareForResume(ResumeTarget(
            target.setting.executionSource(target.model), listOf(lookup),
        )))
        val result = runAgent(request(approvedReply, lookup), hooks).toList()
            .filterIsInstance<AgentEvent.Finished>().single()
        assertEquals(AgentFinishReason.Paused, result.reason)
        assertEquals(1, executions)
        assertEquals("read once", result.message.getTools().single().output.single().let { (it as UIMessagePart.Text).text })

        val changedSetting = (model.providerOverwrite as ProviderSetting.OpenAI).copy(baseUrl = "https://changed.example/v2")
        val changedModel = model.copy(providerOverwrite = changedSetting)
        val changedSettings = settings.copy(providers = listOf(owner.copy(models = listOf(changedModel))))
        val changedScope = LocalTurnScope(changedSettings.localResources(conversation), conversation)
        val changedTarget = checkNotNull(changedSettings.localTarget(conversation, stream = false))
        assertFalse(changedTarget.routeKey() == target.routeKey())
        var staleCall: UIMessagePart.Tool? = null
        val staleHooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) = error("Stale approval must not reach the provider")
            override suspend fun onCheckpoint(message: UIMessage) {
                staleCall = message.getTools().single()
                error("Stop after checking stale approval")
            }
        }
        val staleTool = lookup.copy(executionScope = changedScope.toolBinding("lookup"))
        val staleRun = runCatching { runAgent(request(approvedReply, staleTool), staleHooks).toList() }.exceptionOrNull()
        assertEquals("Stop after checking stale approval", staleRun?.message)
        assertTrue(staleCall?.approvalState is ToolApprovalState.Denied)
        assertEquals(1, executions)
    }

    private fun legacyOpenAiRouteKey(setting: ProviderSetting.OpenAI, model: Model): String {
        val fields = listOf(
            setting.id.toString(), model.id.toString(), model.modelId, setting.baseUrl, setting.apiKey,
            JsonInstant.encodeToString(setting.customHeaders), JsonInstant.encodeToString(model.customHeaders),
            "openai", setting.useResponseApi.toString(),
            if (setting.useResponseApi) setting.responsesPath else setting.chatCompletionsPath,
        )
        return fingerprint(JsonInstant.encodeToString(fields))
    }

    private fun legacyGoogleRouteKey(setting: ProviderSetting.Google, model: Model): String {
        val fields = listOf(
            setting.id.toString(), model.id.toString(), model.modelId, setting.baseUrl, setting.apiKey,
            JsonInstant.encodeToString(setting.customHeaders), JsonInstant.encodeToString(model.customHeaders),
            "google", setting.vertexAI.toString(), setting.projectId, setting.location,
            setting.useServiceAccount.toString(), setting.serviceAccountEmail, setting.privateKey,
            setting.useInteractionsApi.toString(),
        )
        return fingerprint(JsonInstant.encodeToString(fields))
    }

    @Test
    fun `owner target is detached and disabled owner or override is not executable`() {
        val modelId = Uuid.parse("00000000-0000-4000-8000-000000000111")
        val providerHeaders = mutableListOf(CustomHeader("x-provider", "before"))
        val quotaHeaders = mutableListOf(CustomHeader("x-quota", "before"))
        val modelHeaders = mutableListOf(CustomHeader("x-model", "before"))
        val model = Model(id = modelId, modelId = "same-name", customHeaders = modelHeaders)
        val owner = ProviderSetting.OpenAI(
            id = Uuid.parse("00000000-0000-4000-8000-000000000113"),
            baseUrl = "https://owner.example/v1",
            customHeaders = providerHeaders,
            quotaQuery = QuotaQuery(headers = quotaHeaders),
            models = listOf(model),
        )
        val ownerTarget = checkNotNull(Settings(providers = listOf(owner)).targetFor(model))
        owner.baseUrl = "https://changed-owner.example/v1"
        providerHeaders += CustomHeader("x-provider", "after")
        quotaHeaders += CustomHeader("x-quota", "after")
        modelHeaders += CustomHeader("x-model", "after")
        val detachedSetting = ownerTarget.setting as ProviderSetting.OpenAI
        assertEquals("https://owner.example/v1", detachedSetting.baseUrl)
        assertEquals(listOf(CustomHeader("x-provider", "before")), detachedSetting.customHeaders)
        assertEquals(listOf(CustomHeader("x-quota", "before")), detachedSetting.quotaQuery.headers)
        assertEquals(listOf(CustomHeader("x-model", "before")), ownerTarget.model.customHeaders)
        assertTrue(ownerTarget.setting.models.isEmpty())
        assertNull(ownerTarget.model.providerOverwrite)

        val override = ProviderSetting.OpenAI(id = Uuid.parse("00000000-0000-4000-8000-000000000112"), enabled = false)
        val overridden = model.copy(providerOverwrite = override)
        val withOverride = owner.copy(enabled = true, models = listOf(overridden))
        assertNull(Settings(providers = listOf(withOverride)).targetFor(overridden))
        assertNull(Settings(providers = listOf(withOverride.copy(enabled = false))).targetFor(overridden))
    }
}
