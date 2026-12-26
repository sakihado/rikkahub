package me.rerere.rikkahub.data.ai.context

import java.io.IOException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.grok.GrokProvider
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.inspectHistoryTrim
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolReplayBudgetTest {
    private val params = TextGenerationParams(Model("test", requestSizeLimitMb = 1), sessionId = "test")
    private val assistant = UIMessage.assistant("")
    private val accounts = listOf(ProviderSetting.ChatGPT(), ProviderSetting.Grok())
    private val large = "x".repeat(1_100_000)
    private val client = OkHttpClient()

    @Test
    fun `only transmitted custom options change request bytes and input prefix`() = runTest {
        val messages = listOf(UIMessage.user("synthetic"))
        val bodies = mutableListOf<ByteArray>()
        val io = client.newBuilder().addInterceptor { chain ->
            bodies += Buffer().also { chain.request().body!!.writeTo(it) }.readByteArray()
            // Stop at the actual transport boundary, independent of the response format.
            throw IOException("captured")
        }.build()
        val manager = ProviderManager(io, null) { _, _ -> OAuthCredential(accessToken = "fixture") }
        suspend fun compare(route: ProviderSetting, key: String, sent: Boolean = false) {
            suspend fun sample(value: String): RequestBudget {
                val step = StepRequest(messages, params.copy(customBody = listOf(CustomBody(key, JsonPrimitive(value)))))
                val budget = step.measure(route, trackPrefix = true).budget
                val failure = runCatching {
                    manager.getProviderByType(route).generateText(route, messages, step.params)
                }.exceptionOrNull()
                assertEquals("captured", failure?.message)
                return budget
            }
            bodies.clear()
            val small = sample("x")
            val big = sample(large)
            assertEquals(2, bodies.size)
            val delta = bodies.last().size - bodies.first().size
            assertEquals(if (sent) large.length - 1 else 0, delta)
            assertEquals(delta.toLong(), big.bodyBytes - small.bodyBytes)
            assertTrue(small.fits && small.prefix != null)
            assertEquals(!sent, big.fits)
            assertEquals(!sent, big.prefix == small.prefix)
            if (!sent) assertTrue(bodies.first().contentEquals(bodies.last()))
        }
        val normal = ProviderSetting.OpenAI(apiKey = "test", useResponseApi = true)
        compare(normal.copy(restrictedResponses = true), "instructions")
        compare(normal, "instructions", sent = true)
        compare(normal.copy(useResponseApi = false), "tools")
        compare(ProviderSetting.ChatGPT(), "instructions")
        compare(ProviderSetting.Claude(apiKey = "test", messagesCompatibility = true), "cache_control")
        compare(ProviderSetting.Google(apiKey = "test", gatewayCompatibility = true), "toolConfig")
    }

    // Use the same builders and endpoint capabilities as the provider tests without making
    // internal adapters public or needing account credentials, Android logging or network IO.
    private fun wire(route: ProviderSetting, step: StepRequest): String = when (route) {
        is ProviderSetting.Account -> {
            val (owner, getter) = when (route) {
                is ProviderSetting.ChatGPT -> ChatGPTProvider::class.java to "getCODEX_CAPABILITIES"
                is ProviderSetting.Grok -> GrokProvider::class.java to "getGROK_CAPABILITIES"
            }
            val capabilities = Class.forName("${owner.name}Kt").getMethod(getter).invoke(null)
            val build = ResponseAPI::class.java.methods.single {
                it.name.substringBefore('$') == "buildRequestBody" && it.parameterCount == 4
            }
            (build.invoke(ResponseAPI(client), capabilities, step.messages, step.params, true) as JsonObject).toString()
        }
        is ProviderSetting.Google -> {
            val body = GoogleProvider::class.java.getDeclaredMethod(
                "buildCompletionRequestBody", List::class.java, TextGenerationParams::class.java, ProviderSetting.Google::class.java,
            )
            body.isAccessible = true
            (body.invoke(GoogleProvider(client), step.messages, step.params, route) as JsonObject).toString()
        }
        else -> error("Unexpected route")
    }

    private suspend fun checkGrowth(
        route: ProviderSetting,
        sent: Boolean = true,
        opaque: Boolean = true,
        checkWire: (String) -> Unit = {},
        parts: (String) -> List<UIMessagePart>,
    ) {
        suspend fun sample(value: String): Pair<Long, RequestBudget> {
            val step = StepRequest(listOf(assistant.copy(parts = parts(value))), params)
            val original = JsonInstant.encodeToString(step.messages)
            val budget = step.measure(route).budget
            val body = wire(route, step)
            checkWire(body)
            assertEquals(original, JsonInstant.encodeToString(step.messages))
            return body.toByteArray().size.toLong() to budget
        }
        val (smallWire, small) = sample("x")
        val (bigWire, big) = sample(large)
        assertEquals(if (sent) large.length - 1L else 0L, bigWire - smallWire)
        assertEquals(bigWire - smallWire, big.bodyBytes - small.bodyBytes)
        assertTrue(small.fits)
        assertEquals(!sent, big.fits)
        if (opaque) assertEquals(small.inputTokens, big.inputTokens)
        else assertTrue(big.inputTokens > small.inputTokens && big.inputTokens <= big.inputLimit)
    }

    @Test
    fun `Responses replay encrypted reasoning once per id per group and only tokenize the summary`() = runTest {
        val thought = UIMessagePart.Reasoning("not sent")
        val summary = thought.copy(reasoning = "note", reasoningType = ReasoningType.SUMMARY_TEXT,
            metadata = OpenAIReasoningMetadata("rs_1", "duplicate").toMetadata())
        val tool = UIMessagePart.Tool("call", "tool", "{}", listOf(UIMessagePart.Text("ok")))
        for (route in accounts) {
            checkGrowth(route, checkWire = { body ->
                assertTrue("note" in body && "not sent" !in body && "duplicate" !in body)
            }) { value ->
                val part = thought.copy(metadata = OpenAIReasoningMetadata("rs_1", value).toMetadata())
                listOf(part, summary)
            }
            checkGrowth(route) { value ->
                val first = thought.copy(metadata = OpenAIReasoningMetadata("rs_1", "first").toMetadata())
                val next = thought.copy(metadata = OpenAIReasoningMetadata("rs_1", value).toMetadata())
                listOf(first, tool, next)
            }
        }
    }

    @Test
    fun `Responses charge the raw server item once and only credit a safe complete trim`() = runTest {
        fun item(value: String): UIMessagePart.ServerTool {
            val raw = buildJsonObject {
                put("type", "web_search_call")
                put("id", "s")
                put("status", "completed")
                put("output", value)
            }
            return UIMessagePart.ServerTool("s", "web_search", output = JsonPrimitive("parsed-only"),
                status = ServerToolStatus.COMPLETED,
                metadata = ServerToolMetadata(ServerToolProtocol.OPENAI_RESPONSES, call = raw).toMetadata())
        }
        for (route in accounts) {
            checkGrowth(route, opaque = false, checkWire = { assertFalse("parsed-only" in it) }) { listOf(item(it)) }
            val server = item(large)
            val message = assistant.copy(parts = listOf(server))
            val history = ContextHistory(listOf(message), ConversationContext())
            val trim = history.trimStats(route).steps.single()
            val before = StepRequest(history.active.requestHistory(), params).measure(route).budget
            val trimmed = history.manualTrim(route, keep = 0)
            val after = StepRequest(trimmed.active.requestHistory(), params).measure(route).budget
            assertTrue(!before.fits && after.fits)
            assertEquals(trim.savedBytes, before.bodyBytes - after.bodyBytes)
            assertEquals(trim.savedTokens, (before.inputTokens - after.inputTokens).toLong())
            val mixed = message.copy(parts = listOf(UIMessagePart.Reasoning("signed"), server))
            assertTrue(listOf(mixed).inspectHistoryTrim(route).steps.isEmpty())
            assertTrue(listOf(message).inspectHistoryTrim(ProviderSetting.OpenAI()).steps.isEmpty())
        }
    }

    @Test
    fun `GenerateContent counts both server envelopes but only signatures retained for the destination`() = runTest {
        val proxy = ProviderSetting.Google(baseUrl = "https://proxy.example.com/v1beta")
        val vertex = ProviderSetting.Google(vertexAI = true, useServiceAccount = true, projectId = "proj", location = "global")
        fun item(call: String, result: String, text: String = "answer") = UIMessagePart.ServerTool(
            "srv-1", "GOOGLE_SEARCH_WEB", status = ServerToolStatus.COMPLETED,
            metadata = ServerToolMetadata(
                protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT,
                signatureOrigin = "google:${proxy.id}:proxy.example.com",
                call = buildJsonObject {
                    put("thoughtSignature", call)
                    put("toolCall", buildJsonObject { put("id", "srv-1") })
                },
                result = buildJsonObject {
                    put("thoughtSignature", result)
                    put("toolResponse", buildJsonObject { put("response", text) })
                },
            ).toMetadata(),
        )
        for (route in listOf(proxy, vertex)) {
            val keep = route == proxy
            fun checkBody(body: String) {
                assertTrue("toolCall" in body && "answer" in body)
                assertEquals(keep, "thoughtSignature" in body)
            }
            checkGrowth(route, sent = keep, checkWire = ::checkBody) { listOf(item(it, "r")) }
            checkGrowth(route, sent = keep, checkWire = ::checkBody) { listOf(item("c", it)) }
        }
        checkGrowth(vertex, opaque = false) { listOf(item("c", "r", it)) }
    }
}
