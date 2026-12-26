package me.rerere.ai.provider

import java.io.IOException
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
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
    fun `HTTP errors and non-streaming JSON on 200 both trigger one smaller step before any events`() = runTest {
        for (code in listOf(200, 400)) {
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
            val result = runAgent(AgentRequest(manager.getProviderByType(route), route, input), object : AgentHooks {
                override suspend fun prepareStep(messages: List<UIMessage>) = StepRequest(messages, TextGenerationParams(model))
                override suspend fun prepareStep(messages: List<UIMessage>, rejected: StepRequest): StepRequest {
                    repairs++
                    return rejected.copy(messages = messages.takeLast(1))
                }
            }).last()
            assertTrue(result is AgentEvent.Finished)
            assertEquals(1, repairs)
            assertEquals(2, bodies.size)
            assertTrue("be brief" in bodies.first() && "be brief" !in bodies.last())
        }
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
            assertEquals(request.url.host == "gateway.example", "instructions" in body)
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
    fun `Google gateway switches away from Interactions and does not silently mix tools`() = runTest {
        val io = client("""{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""") { req, body ->
            assertEquals("/v1beta/models/demo:generateContent", req.url.encodedPath)
            assertTrue("functionDeclarations" in body.getValue("tools").jsonArray.single().jsonObject)
            assertFalse("toolConfig" in body)
        }
        val route = ProviderSetting.Google(apiKey = "test", useInteractionsApi = true, gatewayCompatibility = true)
        val manager = ProviderManager(io, null) { _, _ -> error("not an account") }
        manager.getProviderByType(route).generateText(route, input, params.copy(
            customBody = listOf(CustomBody("toolConfig", JsonPrimitive("wrong"))),
        ))
    }
}
