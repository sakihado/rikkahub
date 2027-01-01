package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.GoogleToolEncoding
import me.rerere.ai.provider.GoogleToolOptions
import me.rerere.ai.provider.GoogleToolPolicy
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.GoogleFileDataMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.util.AndroidRequestFiles
import me.rerere.ai.util.json
import me.rerere.ai.util.measurementPayload
import me.rerere.ai.util.replayPayload
import me.rerere.ai.util.replayTarget
import me.rerere.ai.util.requestBodyLimitBytes
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class GoogleRequestBudgetTest {
    @Test
    fun `second request charges the actual search envelopes and local signature only when sent`() = runTest {
        val anti = simulatedGoogle()
        val dsh = anti.copy(clientCompat = ClientCompatProfile.DSH,
            dshTools = GoogleToolOptions(GoogleToolPolicy.NATIVE_MIXED, GoogleToolEncoding.SNAKE_CASE))
        val model = Model("demo", abilities = listOf(ModelAbility.TOOL))
        val pad = "x".repeat(8192)
        for (stream in listOf(false, true)) for (route in listOf(anti, dsh)) {
            val small = mixedRound(route, stream, signature = "s", result = "r", model = model)
            val signed = mixedRound(route, stream, signature = "s$pad", result = "r", model = model)
            val text = mixedRound(route, stream, signature = "s", result = "r$pad", model = model)
            fun growth(round: MixedRound, expected: Long) {
                assertEquals(small.measured.first(), round.measured.first())
                assertEquals(small.packets.first().bytes, round.packets.first().bytes)
                val delta = round.packets.last().bytes - small.packets.last().bytes
                assertEquals(expected, delta)
                assertEquals(delta, round.measured.last() - small.measured.last())
            }
            growth(signed, pad.length * 3L)
            growth(text, pad.length.toLong())
            fun tokens(round: MixedRound) = round.second.messages.last().parts
                .filterIsInstance<UIMessagePart.ServerTool>().single().replayPayload(tokensOnly = true)
            assertEquals(tokens(small), tokens(signed))
            assertTrue(pad in tokens(text).second)

            val foreign = route.copy(apiKey = "different")
            val wire = GoogleWire()
            suspend fun downgraded(round: MixedRound): Pair<Long, Long> {
                val step = round.second
                val view = step.measurementPayload(foreign.replayTarget(step.params))
                val packet = wire.send(foreign, step.messages, step.params, stream)
                assertTrue("Historical server tool evidence" in packet.body.toString())
                return packet.bytes to view.bodyBytes(AndroidRequestFiles, exact = true)
            }
            val base = downgraded(small)
            assertEquals(base, downgraded(signed))
            assertEquals(base.first + pad.length to base.second + pad.length, downgraded(text))
        }
    }

    @Test
    fun `interleaved Google searches keep signed wire order and byte deltas in JSON`() = runTest {
        checkSearchOrder(stream = false)
    }

    @Test
    fun `interleaved Google searches keep signed wire order and byte deltas across SSE events`() = runTest {
        checkSearchOrder(stream = true)
    }

    private suspend fun checkSearchOrder(stream: Boolean) {
        val route = simulatedGoogle()
        val model = Model("demo", abilities = listOf(ModelAbility.TOOL))
        fun call(id: String) = """{"toolCall":{"toolType":"GOOGLE_SEARCH_WEB","id":"$id",""" +
            """"args":{"queries":["query-$id"]}},"thoughtSignature":"call-$id"}"""
        fun result(id: String) = """{"toolResponse":{"toolType":"GOOGLE_SEARCH_WEB","id":"$id",""" +
            """"response":{"text":"result-$id"}},"thoughtSignature":"response-$id"}"""
        val events = listOf(call("A"), call("B"), result("A"), result("B"))
        suspend fun replay(parts: List<String>): MixedRound {
            val round = mixedRound(route, stream, model = model, searchParts = parts)
            val contents = round.packets.last().body.getValue("contents").jsonArray
            assertEquals(3, contents.size)
            val sent = contents[1].jsonObject.getValue("parts").jsonArray.map { it.jsonObject }
            // Compare with raw server events, never the already paired display representation.
            assertEquals(parts.map { json.parseToJsonElement(it) }, sent.dropLast(1))
            assertEquals(JsonPrimitive("local-signed"), sent.last()["thoughtSignature"])
            val response = contents[2].jsonObject.getValue("parts").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("local-1"), sent.last().getValue("functionCall").jsonObject["id"])
            assertEquals(JsonPrimitive("local-1"), response.getValue("functionResponse").jsonObject["id"])
            val servers = round.second.messages.last().parts.filterIsInstance<UIMessagePart.ServerTool>()
            assertEquals(listOf("A", "B"), servers.map { it.toolCallId })
            for (server in servers) {
                val meta = checkNotNull(server.metadataAs<ServerToolMetadata>())
                assertEquals(sent.indexOf(meta.call), meta.callIndex)
                assertEquals(sent.indexOf(meta.result), meta.resultIndex)
            }
            return round
        }
        val base = replay(events)
        val pad = "s".repeat(4096)
        val larger = replay(events.map { it.replace("response-A", "response-A$pad").replace("call-B", "call-B$pad") })
        val delta = larger.packets.last().bytes - base.packets.last().bytes
        assertEquals(2L * pad.length, delta)
        assertEquals(delta, larger.measured.last() - base.measured.last())
        assertEquals(base.measured.first(), larger.measured.first())
        // This must not turn into a blanket calls-first or results-in-call-order rule.
        replay(listOf(call("A"), call("B"), result("B"), result("A")))
        replay(listOf(call("A"), result("A"), call("B"), result("B")))
        checkLegacyOrder(route, base.second, stream)
    }

    private suspend fun checkLegacyOrder(route: ProviderSetting.Google, step: StepRequest, stream: Boolean) {
        val wire = GoogleWire()
        val original = json.encodeToString(step.messages)
        val assistant = step.messages.last()
        for (indices in listOf(listOf(null, null, null, null), listOf(0, 1, 0, 1), listOf(2, 3, 0, 1))) {
            val paired = mutableListOf<JsonObject>()
            val legacy = assistant.copy(parts = assistant.parts.map { part ->
                if (part !is UIMessagePart.ServerTool) return@map part
                val meta = checkNotNull(part.metadataAs<ServerToolMetadata>())
                val offset = paired.size
                paired += checkNotNull(meta.call)
                paired += checkNotNull(meta.result)
                part.copy(metadata = meta.copy(callIndex = indices[offset], resultIndex = indices[offset + 1]).toMetadata())
            })
            val history = step.messages.dropLast(1) + legacy
            val packet = wire.send(route, history, step.params, stream)
            val row = packet.body.getValue("contents").jsonArray[1].jsonObject
            assertEquals(paired, row.getValue("parts").jsonArray.dropLast(1))
        }
        assertEquals(original, json.encodeToString(step.messages))
    }

    @Test
    fun `body estimate follows actual declarations encoding and allowed custom fields only`() = runTest {
        val wire = GoogleWire()
        val route = simulatedGoogle()
        val messages = listOf(UIMessage.user("test"))
        val model = Model("demo", abilities = listOf(ModelAbility.TOOL))
        val plain = TextGenerationParams(model)
        val large = "X".repeat(8192)
        val tool = Tool("read", "test", parameters = {
            InputSchema.Obj(buildJsonObject { put("param", buildJsonObject { put("format", large); put("type", "string") }) })
        }) { error("not called") }
        val mixed = plain.copy(tools = listOf(tool), builtInTools = setOf(BuiltInTools.Search))
        suspend fun sample(setting: ProviderSetting.Google, params: TextGenerationParams): Pair<Long, Long> {
            val payload = StepRequest(messages, params).measurementPayload(setting.replayTarget(params))
            val packet = wire.send(setting, messages, params)
            return packet.bytes to payload.bodyBytes(AndroidRequestFiles, exact = true)
        }
        val none = sample(route, plain)
        val native = sample(route, mixed)
        assertTrue(native.first - none.first in 1L..1000L) // generateContent omits unsupported schema keywords
        val snake = route.copy(antigravityTools = GoogleToolOptions(GoogleToolPolicy.NATIVE_MIXED, GoogleToolEncoding.SNAKE_CASE))
        for ((bytes, estimate) in listOf(native, sample(route, mixed.copy(tools = emptyList())),
            sample(route, mixed.copy(builtInTools = emptySet())), sample(snake, mixed))) {
            assertEquals(bytes - none.first, estimate - none.second)
        }
        val blocked = listOf("toolConfig", "TOOL_CONFIG", "cached_content", "cachedContent", "contents", "tools")
            .map { CustomBody(it, JsonPrimitive(large)) }
        assertEquals(native, sample(route, mixed.copy(customBody = blocked)))
        val selected = sample(route, mixed.copy(customBody = blocked + CustomBody("custom", JsonPrimitive(large))))
        assertTrue(selected.first - native.first > large.length)
        assertEquals(selected.first - native.first, selected.second - native.second)
    }

    @Test
    fun `resolve from originals only and share live file handles within the actual resource owner`() = runTest {
        val posted = mutableListOf<String>()
        val uploaded = mutableListOf<Pair<String?, String?>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val owner = request.header("x-goog-api-key") to request.header("tenant")
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            when (request.header("X-Goog-Upload-Command")) {
                "start" -> {
                    uploaded += owner
                    response.header("X-Goog-Upload-URL", "https://example.com/upload/session").body("".toResponseBody()).build()
                }
                "upload, finalize" -> {
                    val id = uploaded.size
                    response.body("""{"file":{"name":"files/$id","uri":"https://example.com/files/$id","state":"ACTIVE"}}""".toResponseBody()).build()
                }
                else -> {
                    val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                    posted += body
                    val id = Regex("example.com/files/(\\d+)").find(body)!!.groupValues[1].toInt()
                    check(uploaded[id - 1] == owner)
                    throw IOException("captured")
                }
            }
        }.build()
        val provider = GoogleProvider(client)
        val file = File.createTempFile("test", ".pdf").apply { writeText("fixture") }
        try {
            val part = UIMessagePart.Document(file.toURI().toString(), "book.pdf", "application/pdf",
                GoogleFileDataMetadata(fileUri = "https://foreign.invalid/files/old").toMetadata())
            val messages = listOf(UIMessage.user("").copy(parts = listOf(part)))
            val route = ProviderSetting.Google(apiKey = "key-a", baseUrl = "https://example.com/v1beta")
            suspend fun send(setting: ProviderSetting.Google, tenant: String = "one") {
                val params = TextGenerationParams(Model("gemini"), customHeaders = listOf(CustomHeader("tenant", tenant)))
                val count = uploaded.size
                StepRequest(messages, params).measurementPayload(setting.replayTarget(params)).bodyBytes(AndroidRequestFiles, true)
                assertEquals(count, uploaded.size)
                val error = runCatching { provider.generateText(setting, messages, params) }.exceptionOrNull()
                assertEquals("captured", error?.message)
                assertTrue("foreign.invalid" !in posted.last())
            }
            send(route)
            send(route.copy(useInteractionsApi = true))
            send(route.copy(apiKey = "key-b"))
            send(route, "two")
            send(route)
            assertEquals(listOf("key-a" to "one", "key-b" to "one", "key-a" to "two"), uploaded)
            assertTrue("files/1" in posted.last())
            assertTrue("foreign.invalid" in part.metadata.toString())
            file.delete()
            assertTrue(runCatching { provider.generateText(route, messages, TextGenerationParams(Model("gemini"))) }
                .exceptionOrNull()?.message.orEmpty().contains("does not exist"))
            assertEquals(5, posted.size)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `post-resolution budget covers all inline parts even with an unowned old handle`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { error("oversized request posted") }.build()
        val provider = GoogleProvider(client)
        val params = TextGenerationParams(Model("gemini-4-pro", requestSizeLimitMb = 1))
        val inline = UIMessagePart.Audio("data:audio/wav;base64,${"A".repeat(510_000)}")
        val old = inline.copy(metadata = GoogleFileDataMetadata(fileUri = "https://example.com/files/1").toMetadata())
        val messages = listOf(UIMessage.user("").copy(parts = listOf(inline, old)))
        for (interactions in listOf(false, true)) {
            val route = ProviderSetting.Google(useInteractionsApi = interactions, useInlineFileUpload = true)
            for (stream in listOf(false, true)) {
                val error = runCatching {
                    if (stream) provider.streamText(route, messages, params).collect()
                    else provider.generateText(route, messages, params)
                }.exceptionOrNull()
                assertTrue(error is IllegalArgumentException &&
                    error.message.orEmpty().contains(params.model.requestBodyLimitBytes.toString()))
            }
        }
    }
}
