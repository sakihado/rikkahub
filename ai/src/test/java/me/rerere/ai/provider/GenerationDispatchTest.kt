package me.rerere.ai.provider

import java.io.IOException
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.providers.configureAccountAuth
import me.rerere.ai.provider.providers.withAccountAuthenticator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationDispatchTest {
    private val input = listOf(UIMessage.system("be brief"), UIMessage.user("hello"))
    private val model = Model("demo", abilities = listOf(ModelAbility.TOOL))
    private val params = TextGenerationParams(
        model = model,
        tools = listOf(Tool("clock", "time", parameters = { InputSchema.Obj(properties = JsonObject(emptyMap())) }) { emptyList() }),
        builtInTools = setOf(BuiltInTools.Search),
        customBody = listOf(CustomBody("tools", JsonPrimitive("bad")), CustomBody("cache_control", JsonPrimitive("bad"))),
    )

    private fun client(response: String, type: String = "application/json", inspect: (Request, JsonObject) -> Unit) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            inspect(req, Json.parseToJsonElement(body).jsonObject)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody(type.toMediaType())).build()
        }.build()

    @Test
    fun `error envelopes and typed failures cannot be completed by DONE in any text protocol`() = runTest {
        val google = ProviderSetting.Google(apiKey = "fixture", useInteractionsApi = false)
        val responses = ProviderSetting.OpenAI(apiKey = "fixture", useResponseApi = true)
        val routes = listOf(google, google.copy(useInteractionsApi = true), ProviderSetting.Claude(apiKey = "fixture"),
            responses, responses.copy(useResponseApi = false))
        val error = """{"code":"input_too_long","message":"too large"}"""
        val envelope = """{"error":$error}"""
        for (route in routes) {
            val cases = buildList {
                add("data: $envelope")
                add("event: error\ndata: $error")
                if (route == google) add("data: [$envelope]")
                if (route == responses) add("event: response.failed\ndata: {\"response\":$envelope}")
                if (route is ProviderSetting.Google && route.useInteractionsApi) {
                    add("data: {\"event_type\":\"interaction.failed\",\"interaction\":$envelope}")
                }
            }
            for (event in cases) {
                val io = client("$event\n\ndata: [DONE]\n\n", "text/event-stream") { _, _ -> }
                val provider = ProviderManager(io, null) { _, _ -> error("unexpected account") }.getProviderByType(route)
                val failure = runCatching { provider.streamText(route, input, TextGenerationParams(model)).toList() }.exceptionOrNull()
                assertTrue("${route.name}: $event: $failure", failure is HttpException)
                assertEquals(200, (failure as HttpException).rawHttpStatus)
                assertEquals("input_too_long", failure.code)
            }
        }
    }

    @Test
    fun `streaming JSON input rejection only triggers recovery on 200 400 or 422 not 429 or 502`() = runTest {
        for (code in listOf(200, 400, 422, 429, 502)) {
            val bodies = mutableListOf<String>()
            val io = OkHttpClient.Builder().addInterceptor { chain ->
                bodies += Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
                val reject = bodies.size == 1
                val response = if (reject) {
                    """{"error":{"message":"too large","code":"context_length_exceeded"}}""".toResponseBody("application/json".toMediaType())
                } else {
                    "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"done\"}}\n\n".toResponseBody("text/event-stream".toMediaType())
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(if (reject) code else 200).message("fixture").body(response).build()
            }.build()
            val manager = ProviderManager(io, null) { _, _ -> error("not an account") }
            val route: ProviderSetting = ProviderSetting.OpenAI(apiKey = "test", useResponseApi = true)
            var repairs = 0
            val events = runAgent(AgentRequest(manager.getProviderByType(route), route, input), object : AgentHooks {
                override suspend fun prepareStep(messages: List<UIMessage>) = StepRequest(messages, TextGenerationParams(model))
                override suspend fun prepareStep(messages: List<UIMessage>, rejected: StepRequest): StepRequest {
                    repairs++
                    return rejected.copy(messages = messages.takeLast(1))
                }
            })
            if (code == 429 || code == 502) {
                val failure = runCatching { events.last() }.exceptionOrNull()
                assertEquals(0, repairs)
                assertEquals(1, bodies.size)
                assertTrue(failure is HttpException)
                assertEquals(code, (failure as HttpException).rawHttpStatus)
                assertEquals("context_length_exceeded", failure.code)
                assertEquals("too large", failure.message)
                continue
            }
            assertTrue(events.last() is AgentEvent.Finished)
            assertEquals(1, repairs)
            assertEquals(2, bodies.size)
            assertTrue("be brief" in bodies.first() && "be brief" !in bodies.last())
        }
    }

    @Test
    fun `rejected JSON preserves transport and provider facts in both modes`() = runTest {
        val route = ProviderSetting.OpenAI(apiKey = "test", useResponseApi = true)
        for (code in listOf(200, 400, 422, 429, 502)) {
            val io = OkHttpClient.Builder().addInterceptor { chain ->
                val body = """{"error":{"message":"limit","code":"context_length_exceeded"}}"""
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }.build()
            val provider = ProviderManager(io, null) { _, _ -> error("not an account") }.getProviderByType(route)
            for (stream in listOf(true, false)) {
                val failure = runCatching {
                    if (stream) provider.streamText(route, input, params).toList()
                    else provider.generateText(route, input, params)
                }.exceptionOrNull() as HttpException
                assertEquals(code, failure.rawHttpStatus)
                assertEquals("context_length_exceeded", failure.code)
            }
        }
    }

    @Test
    fun `gateway failure without JSON stays a server error in both modes`() = runTest {
        val io = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(502).message("Bad Gateway")
                .body("gateway unavailable".toResponseBody("text/plain".toMediaType())).build()
        }.build()
        val route = ProviderSetting.OpenAI(apiKey = "test", useResponseApi = true)
        val provider = ProviderManager(io, null) { _, _ -> error("not an account") }.getProviderByType(route)
        val stream = runCatching { provider.streamText(route, input, params).toList() }.exceptionOrNull() as HttpException
        val json = runCatching { provider.generateText(route, input, params) }.exceptionOrNull() as HttpException
        assertEquals(502, stream.rawHttpStatus)
        assertEquals(502, json.rawHttpStatus)
        assertEquals("Failed to get response: 502 gateway unavailable", json.message)
    }

    @Test
    fun `disconnect after SSE opens preserves the transport failure`() = runTest {
        val io = OkHttpClient.Builder().addInterceptor { chain ->
            val stream = object : ForwardingSource(Buffer()) {
                override fun read(sink: Buffer, byteCount: Long): Long = throw IOException("lost SSE connection")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(stream.buffer().asResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val manager = ProviderManager(io, null) { _, _ -> error("not an account") }
        val route = ProviderSetting.OpenAI(apiKey = "test", useResponseApi = true)
        val failure = runCatching { manager.getProviderByType(route).streamText(route, input, params).toList() }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("lost SSE connection", failure?.message)
    }

    @Test
    fun `account retry honors the source guard after the refreshed credential returns`() = runTest {
        suspend fun retry(expire: Boolean): Request? {
            var allowed = true
            val account = ProviderSetting.Grok(credential = OAuthCredential("initial"))
            val credentials = AccountCredentialProvider { _, rejected ->
                if (rejected == null) OAuthCredential("initial") else {
                    assertEquals("initial", rejected)
                    allowed = !expire
                    OAuthCredential("refreshed")
                }
            }
            val request = withContext(GenerationBinding({}, null, beforeSend = { check(allowed) })) {
                Request.Builder().url("https://test.invalid/responses").apply {
                    configureAccountAuth(credentials, account, emptyList()) {}
                }.build()
            }
            val rejected = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("expired").build()
            // Use the actual authenticator outside the generating coroutine, without network IO.
            return OkHttpClient().withAccountAuthenticator(credentials).authenticator.authenticate(null, rejected)
        }
        assertEquals("Bearer refreshed", retry(false)?.header("Authorization"))
        assertEquals(null, retry(true))
    }

    @Test
    fun `same Responses stream transport keeps account auth and API key requests isolated across collections`() = runTest {
        val trace = """data: {"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"ok"}

            |data: {"type":"response.completed","response":{"id":"resp_1","status":"completed"}}
            |
            |
        """.trimMargin()
        val requests = mutableListOf<String>()
        val io = client(trace, "text/event-stream") { request, body ->
            requests += request.url.host + ":" + request.header("Authorization")
            assertEquals(JsonPrimitive(true), body["stream"])
            assertEquals(JsonPrimitive(false), body["store"])
            assertFalse("temperature" in body)
            assertFalse("instructions" in body)
            assertEquals("developer", body.getValue("input").jsonArray.first().jsonObject["role"]?.let { (it as JsonPrimitive).content })
            assertEquals(ClientCompatRegistry.CODEX_ORIGINATOR, request.header("originator"))
        }
        var refreshes = 0
        val manager = ProviderManager(io, null) { _, _ -> OAuthCredential(accessToken = "account-${++refreshes}") }
        val chat = ProviderSetting.ChatGPT()
        val key = ProviderSetting.OpenAI(baseUrl = "https://gateway.example/v1", apiKey = "key", restrictedResponses = true)
        val request = TextGenerationParams(model, customBody = listOf(
            CustomBody("stream", JsonPrimitive(false)), CustomBody("temperature", JsonPrimitive(1)), CustomBody("store", JsonPrimitive(true)),
        ))
        val stream = manager.getProviderByType(chat).streamText(chat, input, request)
        for (flow in listOf(stream, manager.getProviderByType(key).streamText(key, input, request), stream)) {
            val chunks = flow.toList()
            assertEquals(1, chunks.filterIsInstance<StreamChunk.TextDelta>().size)
            assertEquals(1, chunks.filterIsInstance<StreamChunk.Finish>().size)
        }
        assertEquals(listOf("chatgpt.com:Bearer account-1", "gateway.example:Bearer key", "chatgpt.com:Bearer account-2"), requests)
    }

    @Test
    fun `Messages gateway keeps native tools and explicit cache breakpoints only`() = runTest {
        val io = client("""{"content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn"}""") { req, body ->
            assertEquals("/v1/messages", req.url.encodedPath)
            assertEquals(listOf("2023-06-01"), req.headers.values("anthropic-version"))
            assertFalse("cache_control" in body)
            val tools = body.getValue("tools").jsonArray
            assertEquals(JsonPrimitive("clock"), tools.first().jsonObject["name"])
            assertEquals(JsonPrimitive("web_search_20250305"), tools.last().jsonObject["type"])
            assertTrue("cache_control" in tools.last().jsonObject)
        }
        val route = ProviderSetting.Claude(apiKey = "test", promptCaching = true, messagesCompatibility = true)
        val manager = ProviderManager(io, null) { _, _ -> error("not an account") }
        manager.getProviderByType(route).generateText(route, input, params.copy(
            customHeaders = listOf(CustomHeader("Anthropic-Version", "wrong")),
        ))
    }

    @Test
    fun `Google array errors retain HTTP status provider code and signature hint`() = runTest {
        val io = OkHttpClient.Builder().addInterceptor { chain ->
            val body = """[{"error":{"message":"invalid thought signature","code":"INVALID_ARGUMENT"}}]"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(400).message("Bad Request")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val route = ProviderSetting.Google(apiKey = "test", useInteractionsApi = false)
        val provider = ProviderManager(io, null) { _, _ -> error("not an account") }.getProviderByType(route)
        val failure = runCatching {
            provider.streamText(route, input, TextGenerationParams(model)).toList()
        }.exceptionOrNull() as HttpException
        assertEquals(400, failure.rawHttpStatus)
        assertEquals("INVALID_ARGUMENT", failure.code)
        assertTrue(failure.message.orEmpty().startsWith("invalid thought signature"))
        assertTrue("忽略本条思考签名" in failure.message.orEmpty())
    }

    @Test
    fun `Google prompt block on HTTP 200 is reported by the server`() = runTest {
        val io = client("""{"promptFeedback":{"blockReason":"SAFETY"}}""") { _, _ -> }
        val route = ProviderSetting.Google(apiKey = "test", useInteractionsApi = false)
        val provider = ProviderManager(io, null) { _, _ -> error("not an account") }.getProviderByType(route)
        val failure = runCatching { provider.generateText(route, input, TextGenerationParams(model)) }.exceptionOrNull()
        assertTrue(failure is HttpException)
        assertEquals("Prompt feedback: SAFETY", failure?.message)
        assertEquals(200, (failure as HttpException).rawHttpStatus)
        assertEquals("SAFETY", failure.code)
    }

    @Test
    fun `Google gateway switches away from Interactions and does not silently mix tools`() = runTest {
        val io = client("""{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""") { req, body ->
            assertEquals("/v1beta/models/demo:generateContent", req.url.encodedPath)
            assertTrue("functionDeclarations" in body.getValue("tools").jsonArray.single().jsonObject)
            assertFalse("toolConfig" in body)
        }
        val route = ProviderSetting.Google(apiKey = "test", useInteractionsApi = true, gatewayCompatibility = true)
        val manager = ProviderManager(io, null) { _, _ -> error("not an account") }
        manager.getProviderByType(route).generateText(route, input, params.copy(
            builtInTools = emptySet(),
            customBody = listOf(CustomBody("toolConfig", JsonPrimitive("wrong"))),
        ))
    }

    @Test
    fun `client compatibility profiles apply across generation and model discovery for OpenAI Claude Google and DSH`() = runTest {
        val capturedHeaders = mutableListOf<okhttp3.Headers>()
        val capturedBodies = mutableListOf<JsonObject?>()
        val io = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            capturedHeaders += req.headers
            val rawBody = req.body?.let { Buffer().also { buf -> it.writeTo(buf) }.readUtf8() }
            capturedBodies += rawBody?.takeIf { it.isNotBlank() }?.let { Json.parseToJsonElement(it).jsonObject }
            val jsonResp = when {
                req.url.encodedPath.endsWith("/models") && req.url.encodedPath.contains("v1beta") ->
                    """{"models":[{"name":"models/demo","supportedGenerationMethods":["generateContent"]}]}"""
                req.url.encodedPath.endsWith("/models") ->
                    """{"data":[{"id":"demo"}]}"""
                req.url.encodedPath.endsWith("/responses") ->
                    """{"id":"r1","model":"demo","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}]}"""
                req.url.encodedPath.endsWith("/chat/completions") ->
                    """{"id":"c1","model":"demo","choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
                req.url.encodedPath.endsWith("/messages") ->
                    """{"content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn"}"""
                else ->
                    """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}"""
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(jsonResp.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val manager = ProviderManager(io, null) { _, _ -> error("not an account") }
        val sessionParams = params.copy(sessionId = "sess-12345678")

        // 1. OpenAI + Codex
        val openAiCodex = ProviderSetting.OpenAI(
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "k1",
            useResponseApi = false,
            clientCompat = ClientCompatProfile.CODEX,
        )
        manager.getProviderByType(openAiCodex).listModels(openAiCodex)
        assertTrue(capturedHeaders.last()["User-Agent"]!!.startsWith("codex_cli_rs/${ClientCompatVersions.CODEX_CLI}"))
        assertEquals("codex_cli_rs", capturedHeaders.last()["originator"])
        manager.getProviderByType(openAiCodex).generateText(openAiCodex, input, sessionParams)
        assertEquals("sess-12345678", capturedHeaders.last()["session-id"])
        assertEquals(null, capturedHeaders.last()["X-Session-ID"])
        assertEquals(null, capturedHeaders.last()["X-Title"])

        // 2. OpenAI + DSH (keeps Chat Completions when useResponseApi = false)
        val openAiDsh = ProviderSetting.OpenAI(
            baseUrl = "https://gateway.example/v1",
            apiKey = "k1",
            useResponseApi = false,
            clientCompat = ClientCompatProfile.DSH,
        )
        manager.getProviderByType(openAiDsh).generateText(openAiDsh, input, sessionParams)
        assertEquals(ClientCompatRegistry.userAgentFor(ClientCompatProfile.DSH), capturedHeaders.last()["User-Agent"])
        assertTrue("messages" in checkNotNull(capturedBodies.last()))

        // 3. Claude + Claude Code
        val claudeCode = ProviderSetting.Claude(
            baseUrl = "https://relay.example/v1",
            apiKey = "k2",
            promptCaching = true,
            clientCompat = ClientCompatProfile.CLAUDE_CODE,
        )
        manager.getProviderByType(claudeCode).listModels(claudeCode)
        assertEquals(ClientCompatRegistry.userAgentFor(ClientCompatProfile.CLAUDE_CODE), capturedHeaders.last()["User-Agent"])
        assertEquals("cli", capturedHeaders.last()["x-app"])
        manager.getProviderByType(claudeCode).generateText(claudeCode, input, sessionParams)
        assertEquals("sess-12345678", capturedHeaders.last()["x-claude-code-session-id"])
        val claudeBody = checkNotNull(capturedBodies.last())
        assertFalse("cache_control" in claudeBody)
        val sysBlocks = claudeBody.getValue("system").jsonArray
        assertEquals(
            ClientCompatRegistry.CLAUDE_CODE_SYSTEM_PROMPT,
            sysBlocks[0].jsonObject.getValue("text").let { (it as JsonPrimitive).content },
        )
        assertEquals("be brief", sysBlocks[1].jsonObject.getValue("text").let { (it as JsonPrimitive).content })
        assertTrue("cache_control" in sysBlocks[1].jsonObject)
        val userId = claudeBody.getValue("metadata").jsonObject.getValue("user_id").let { (it as JsonPrimitive).content }
        assertTrue(userId.endsWith("_session_sess-12345678"))

        // 4. Google + Antigravity and Google + DSH
        for (profile in listOf(ClientCompatProfile.ANTIGRAVITY, ClientCompatProfile.DSH)) {
            val googleCompat = ProviderSetting.Google(
                baseUrl = "https://relay.example/v1beta",
                apiKey = "k3",
                useInteractionsApi = true,
                clientCompat = profile,
                customHeaders = listOf(CustomHeader("user-AGENT", "channel")),
            )
            manager.getProviderByType(googleCompat).listModels(googleCompat)
            assertEquals(ClientCompatRegistry.userAgentFor(profile), capturedHeaders.last()["User-Agent"])
            manager.getProviderByType(googleCompat).generateText(googleCompat, input, sessionParams.copy(
                builtInTools = emptySet(), customHeaders = listOf(CustomHeader("USER-agent", "request")),
            ))
            assertEquals(ClientCompatRegistry.userAgentFor(profile), capturedHeaders.last()["User-Agent"])
            assertTrue("contents" in checkNotNull(capturedBodies.last()))
        }
    }
}
