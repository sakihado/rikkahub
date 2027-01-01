package me.rerere.rikkahub.data.ai.context

import java.io.IOException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.ui.AttachmentBudgetMetadata
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.GoogleToolEncoding
import me.rerere.ai.provider.GoogleToolOptions
import me.rerere.ai.provider.GoogleToolPolicy
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.OpenRouterReasoningMetadata
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.CitationScope
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.GoogleInteractionsMetadata
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.executionSegmentAt
import me.rerere.ai.ui.executionSourceAt
import me.rerere.ai.ui.projectParts
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.inspectHistoryTrim
import me.rerere.ai.util.measurementPayload
import me.rerere.ai.util.replayTarget
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.routeKey
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolReplayBudgetTest {
    private val params = TextGenerationParams(Model("test", requestSizeLimitMb = 1, abilities = listOf(ModelAbility.TOOL)), sessionId = "test")
    private val assistant = UIMessage.assistant("")
    private val accounts = listOf(ProviderSetting.ChatGPT(), ProviderSetting.Grok())
    private val large = "x".repeat(1_100_000)
    private val client = OkHttpClient()

    @Test
    fun `only effective Google policy and encoding change request binding and budget prefix`() = runTest {
        val route = ProviderSetting.Google(clientCompat = ClientCompatProfile.ANTIGRAVITY)
        val mixed = GoogleToolOptions(GoogleToolPolicy.NATIVE_MIXED)
        val step = StepRequest(listOf(UIMessage.user("synthetic")), params)
        suspend fun keys(setting: ProviderSetting.Google): Pair<String, String> {
            val target = LocalExecutionTarget(params.model, setting, false)
            assertEquals(LocalExecutionTarget(params.model, route, false).routeKey(), target.routeKey())
            val prefix = step.measure(setting, trackPrefix = true, meter = AppRequestMeter).budget.prefix
            return target.requestKey to checkNotNull(prefix).protocol
        }
        val initial = keys(route)
        assertEquals(initial, keys(route.copy(dshTools = mixed, normalTools = mixed)))
        assertEquals(initial, keys(route.copy(antigravityTools = GoogleToolOptions(
            GoogleToolPolicy.MANUAL_EXCLUSIVE, GoogleToolEncoding.SNAKE_CASE,
        ))))
        val active = listOf(initial, keys(route.copy(antigravityTools = mixed)),
            keys(route.copy(antigravityTools = mixed.copy(encoding = GoogleToolEncoding.SNAKE_CASE))),
            keys(route.copy(antigravityTools = GoogleToolOptions(GoogleToolPolicy.SEPARATE_REQUEST))))
        assertEquals(active.size, active.distinctBy { it.first }.size)
        assertEquals(active.size, active.distinctBy { it.second }.size)
    }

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
                val budget = step.measure(route, trackPrefix = true, meter = AppRequestMeter).budget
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

    // Stop at the transport boundary, including account wrappers which select streaming.
    private suspend fun wire(route: ProviderSetting, step: StepRequest): String {
        val posted = mutableListOf<String>()
        val io = client.newBuilder().addInterceptor { chain ->
            posted += Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            throw IOException("captured")
        }.build()
        val manager = ProviderManager(io, null) { _, _ -> OAuthCredential(accessToken = "fixture") }
        val failure = runCatching {
            manager.getProviderByType(route).generateText(route, step.messages, step.params)
        }.exceptionOrNull()
        assertEquals("captured", failure?.message)
        return posted.single()
    }

    private fun sourced(route: ProviderSetting, parts: List<UIMessagePart>) = assistant.copy(
        parts = parts, executionSegments = listOf(ExecutionSegment(0, parts.size, route.executionSource(params.model), noUserAnchor = true)),
    )

    private suspend fun checkGrowth(
        route: ProviderSetting,
        origin: ProviderSetting = route,
        sent: Boolean = true,
        opaque: Boolean = true,
        checkWire: (String) -> Unit = {},
        parts: (String) -> List<UIMessagePart>,
    ) {
        suspend fun sample(value: String): Pair<Long, RequestBudget> {
            val step = StepRequest(listOf(sourced(origin, parts(value))), params)
            val original = JsonInstant.encodeToString(step.messages)
            val project = ContextBaselineWorkloads.offlineCompiler(route, params.model)
                .preparation(route, params, null, AppRequestMeter)
            val measured = project(ContextProjection(null, step.messages))
            val budget = measured.budget
            // The real Google file resolver refuses even synthetic over-limit bodies.
            // Relax only the transport cap for observation, not for the budget assertion.
            val uncapped = params.copy(model = params.model.copy(requestSizeLimitMb = 0))
            val body = wire(route, measured.step.copy(params = uncapped))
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
    fun `actual preparation tracks tool schema and omitted attachment independently through wire encoding`() = runTest {
        val model = params.model.copy(inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
        val user = UIMessage.user("inspect")
        val bytes = "YWJj".repeat(800)
        val image = UIMessagePart.Image("data:image/png;base64,$bytes")
        for (route in listOf(ProviderSetting.OpenAI(apiKey = "test", useResponseApi = true), ProviderSetting.Claude(apiKey = "test"))) {
            val compiler = ContextBaselineWorkloads.offlineCompiler(route, model)
            val manager = ContextManager(route, meter = AppRequestMeter) { _, _ -> error("no handoff") }
            suspend fun sample(description: String, omitted: Boolean): Pair<String, RequestBudget> {
                val attachment = if (omitted) image.copy(metadata = AttachmentBudgetMetadata(omitted = true).toMetadata()) else image
                val source = user.copy(parts = user.parts + attachment)
                val tool = Tool("inspect", description) { error("not executed") }
                val active = params.copy(model = model, tools = listOf(tool))
                val prepared = manager.prepare(
                    ContextHistory(listOf(source), ConversationContext()), { throw it },
                    project = compiler.preparation(route, active, null, AppRequestMeter),
                )
                prepared.budget.requireDispatch(AppRequestMeter.files, null)
                val body = wire(route, prepared.request)
                assertTrue(description in body)
                assertEquals(!omitted, bytes in body)
                return body to prepared.budget
            }
            val (smallWire, small) = sample("read", false)
            val (largeWire, big) = sample("read".repeat(400), false)
            assertEquals((largeWire.length - smallWire.length).toLong(), big.bodyBytes - small.bodyBytes)
            assertTrue(big.inputTokens > small.inputTokens && big.prefix != small.prefix)
            val (omittedWire, omitted) = sample("read", true)
            assertTrue(omittedWire.length < smallWire.length && omitted.bodyBytes < small.bodyBytes)
            assertTrue(checkNotNull(small.prefix).media.isNotEmpty())
            assertTrue(checkNotNull(omitted.prefix).media.isEmpty())
            assertEquals(small.costs?.toolDefinitions, omitted.costs?.toolDefinitions)
        }
    }

    @Test
    fun `unencodable historical media cannot grow the body tokens or prefix but native video still does`() = runTest {
        val open = ProviderSetting.OpenAI(apiKey = "test", useResponseApi = true)
        val original = UIMessage.user("look")
        val later = listOf(UIMessage.assistant("done"), UIMessage.user("next"))
        suspend fun sample(route: ProviderSetting, data: String): Pair<String, RequestBudget> {
            val message = original.copy(parts = original.parts + listOf(
                UIMessagePart.Audio("data:audio/wav;base64,$data"), UIMessagePart.Video("data:video/mp4;base64,$data"),
            ))
            val step = StepRequest(listOf(message) + later, params)
            val prepared = step.measure(route, trackPrefix = true, meter = AppRequestMeter)
            val body = wire(route, prepared.step)
            assertEquals(body, wire(route, step))
            return body to prepared.budget
        }
        for (target in listOf(open, ProviderSetting.Claude(apiKey = "fixture"))) {
            val (small, before) = sample(target, "AAAA")
            val (big, after) = sample(target, large)
            assertTrue("audio" in small && "video" in small && "base64" !in small)
            assertEquals(small, big)
            assertEquals(before.bodyBytes, after.bodyBytes)
            assertEquals(before.inputTokens, after.inputTokens)
            assertEquals(before.prefix, after.prefix)
            assertTrue(checkNotNull(after.prefix).media.isEmpty())
            after.requireChatFits()
        }
        val (video, native) = sample(open.copy(useResponseApi = false), large)
        assertTrue("video_url" in video && "audio/wav" !in video && !native.canSendChat)
        assertEquals(1, checkNotNull(native.prefix).media.size)
    }

    @Test
    fun `Chat takes only the first reasoning until all parallel results then opens a fresh slot`() = runTest {
        val route = ProviderSetting.OpenAI(useResponseApi = false, includeHistoryReasoning = true, apiKey = "test")
        fun call(id: String) = UIMessagePart.Tool(id, "read", "{}", listOf(UIMessagePart.Text("returned-$id")), stepIndex = 1)
        checkGrowth(route, sent = false, checkWire = { body ->
            assertTrue("first-thought" in body && "next-thought" in body && "skipped" !in body)
            assertTrue("returned-X" in body && "returned-Y" in body)
        }) { data -> listOf(
            UIMessagePart.Reasoning("first-thought"), call("X").copy(followingPartCount = 1),
            UIMessagePart.Reasoning("skipped-$data"), call("Y").copy(followingPartCount = 1), UIMessagePart.Text("tail"),
            UIMessagePart.Reasoning("next-thought"), UIMessagePart.Text("done"),
        ) }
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
            val message = sourced(route, listOf(server))
            val history = ContextHistory(listOf(message), ConversationContext())
            val trim = history.trimStats(route, params = params, meter = AppRequestMeter).steps.single()
            val before = StepRequest(history.active.requestHistory(), params).measure(route, meter = AppRequestMeter).budget
            val trimmed = history.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, route, model = params.model, meter = AppRequestMeter).candidate
            val after = StepRequest(trimmed.active.requestHistory(), params).measure(route, meter = AppRequestMeter).budget
            assertTrue(!before.fits && after.fits)
            assertEquals(trim.savedBytes, before.bodyBytes - after.bodyBytes)
            assertEquals(trim.savedTokens, (before.inputTokens - after.inputTokens).toLong())
            val mixed = message.copy(parts = listOf(UIMessagePart.Reasoning("signed"), server))
            assertTrue(listOf(mixed).inspectHistoryTrim(route.replayTarget(params)).steps.isEmpty())
            assertTrue(listOf(message).inspectHistoryTrim(ProviderSetting.OpenAI().replayTarget(params)).steps.isEmpty())
        }
    }

    @Test
    fun `GenerateContent counts both server envelopes but only signatures retained for the destination`() = runTest {
        val proxy = ProviderSetting.Google(baseUrl = "https://proxy.example.com/v1beta")
        val other = proxy.copy(apiKey = "other-owner")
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
                    put("toolResponse", buildJsonObject { put("id", "srv-1"); put("response", text) })
                },
            ).toMetadata(),
        )
        for (route in listOf(proxy, other)) {
            val keep = route == proxy
            fun checkBody(body: String) {
                assertTrue("answer" in body)
                assertEquals(keep, "toolCall" in body)
                assertEquals(keep, "thoughtSignature" in body)
            }
            checkGrowth(route, origin = proxy, sent = keep, checkWire = ::checkBody) { listOf(item(it, "r")) }
            checkGrowth(route, origin = proxy, sent = keep, checkWire = ::checkBody) { listOf(item("c", it)) }
        }
        checkGrowth(other, origin = proxy, opaque = false) { listOf(item("c", "r", it)) }
    }
    @Test
    fun `same protocol different channels A B B A preserves only compatible items and paired work`() = runTest {
        val a = ProviderSetting.OpenAI(apiKey = "one", useResponseApi = true)
        val b = a.copy(apiKey = "two") // Same URL, provider UUID, model UUID and protocol.
        val sa = a.executionSource(params.model)
        val sb = b.executionSource(params.model)
        val prompt = UIMessage.user("finish project")
        fun thought(tag: String) = UIMessagePart.Reasoning("hidden-$tag",
            metadata = OpenAIReasoningMetadata("rs_$tag", "sealed-$tag").toMetadata())
        fun call(id: String, step: Int) = UIMessagePart.Tool(id, "write", "{}",
            listOf(UIMessagePart.Text("work-$id")), stepIndex = step)
        val parts = listOf(thought("A"), call("1", 1), call("2", 1), thought("B"), call("3", 2), UIMessagePart.Text("answer"))
        val reply = assistant.copy(parts = parts, committedPartCount = parts.size, executionSegments = listOf(
            ExecutionSegment(0, 3, sa, userAnchor = prompt.id), ExecutionSegment(3, 6, sb, userAnchor = prompt.id),
        ))
        val original = listOf(prompt, reply, UIMessage.user("next"))
        val saved = JsonInstant.encodeToString(original)
        val history = ContextHistory(original, ConversationContext())
        val compiled = StepRequest(ContextProjection(history).render().requestHistory(), params)
        for (route in listOf(a, b, b, a)) {
            val measured = compiled.measure(route, trackPrefix = true, meter = AppRequestMeter)
            val body = wire(route, measured.step)
            assertEquals(body, wire(route, compiled)) // direct unmeasured dispatch must make the same decision
            assertEquals(route == a, "sealed-A" in body)
            assertEquals(route == b, "sealed-B" in body)
            assertFalse("hidden-" in body)
            assertTrue("answer" in body && "finish project" in body && "next" in body)
            val items = JsonInstant.parseToJsonElement(body).jsonObject.getValue("input").jsonArray.map { it.jsonObject }
            assertEquals(listOf("1", "2", "1", "2", "3", "3"), items.mapNotNull { it["call_id"]?.jsonPrimitive?.content })
            assertEquals(listOf("work-1", "work-2", "work-3"), items.mapNotNull { it["output"]?.jsonPrimitive?.content })
            val counted = compiled.measurementPayload(route.replayTarget(params)).messages[1]
            assertEquals(sb, counted.executionSourceAt(3))
            assertEquals(4, counted.executionSegmentAt(3)?.originalIndex(3))
            assertEquals(saved, JsonInstant.encodeToString(original))
        }
        val limited = params.copy(model = params.model.copy(abilities = emptyList(), providerInputLimit = 64))
        val fallback = compiled.copy(params = limited).measure(b, meter = AppRequestMeter)
        assertFalse(fallback.budget.fits)
        val evidence = wire(b, fallback.step)
        assertTrue("work-1" in evidence && "work-3" in evidence && "ref=history://" in evidence)
        assertFalse("function_call" in evidence || "sealed-" in evidence)
        assertEquals(null, fallback.step.messages[1].executionSourceAt(0))
        val excluded = ContextHistory(original, ConversationContext(excludedMessages = setOf(prompt.id)))
        val detached = wire(a, StepRequest(ContextProjection(excluded).render(), params))
        assertFalse("sealed-A" in detached || "finish project" in detached)
        assertTrue("work-1" in detached)
        val slice = reply.projectParts(listOf(parts[0], parts[2], parts[3], parts[4], parts[5])) { if (it == 0) it else it + 1 }
        val sliced = wire(a, StepRequest(listOf(prompt, slice), params))
        assertTrue("work-2" in sliced && "work-1" !in sliced && "sealed-A" !in sliced)
        assertFalse("\"call_id\":\"2\"" in sliced)
        val uncertain = reply.copy(parts = parts.toMutableList().apply {
            set(2, call("2", 1).copy(output = emptyList(), approvalState = ToolApprovalState.Pending, outcomeUnknown = true))
        })
        val interrupted = wire(b, StepRequest(listOf(prompt, uncertain), params))
        assertTrue("work-1" in interrupted && "work-2" !in interrupted && "UNKNOWN" in interrupted)
        assertTrue("sealed-B" in interrupted && "\"call_id\":\"1\"" !in interrupted)
    }

    @Test
    fun `private dialects charge only the real wire and never convert to foreign reasoning or text`() = runTest {
        val google = ProviderSetting.Google(apiKey = "a")
        val interactions = google.copy(useInteractionsApi = true)
        val claude = ProviderSetting.Claude(apiKey = "a")
        val router = ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1", apiKey = "a")
        val origin = "google:${google.id}:generativelanguage.googleapis.com"
        fun parts(meta: JsonObject) = listOf(UIMessagePart.Reasoning("private-note", metadata = meta), UIMessagePart.Text("public"))
        checkGrowth(claude) { parts(ClaudeReasoningMetadata(signature = it).toMetadata()) }
        checkGrowth(claude) { parts(ClaudeReasoningMetadata(redactedData = it).toMetadata()) }
        checkGrowth(interactions) { parts(GoogleInteractionsMetadata(it).toMetadata()) }
        checkGrowth(google) { parts(GoogleThoughtMetadata(it, origin).toMetadata()) }
        checkGrowth(router, checkWire = { assertTrue("reasoning_details" in it && "private-note" !in it) }) { data ->
            parts(OpenRouterReasoningMetadata(buildJsonArray {
                add(buildJsonObject { put("type", "reasoning.encrypted"); put("data", data) })
            }).toMetadata())
        }
        for (foreign in listOf(router, interactions, google, claude.copy(apiKey = "b"))) {
            checkGrowth(foreign, origin = claude, sent = false, checkWire = { body ->
                assertTrue("public" in body && "private-note" !in body && "thinking" !in body)
            }) { parts(ClaudeReasoningMetadata(signature = it).toMetadata()) }
        }
        val old = assistant.copy(legacyModelId = params.model.id, parts = parts(GoogleThoughtMetadata("private-sig", origin).toMetadata()))
        val body = wire(google, StepRequest(listOf(old), params))
        assertTrue("public" in body && "private-sig" !in body && "private-note" !in body)
    }

    @Test
    fun `pause turn retains temporary Claude blocks but not foreign historical envelopes`() = runTest {
        val posted = mutableListOf<String>()
        val io = client.newBuilder().addInterceptor { chain ->
            posted += Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            val response = when (posted.size) {
                1 -> """{"id":"first","stop_reason":"pause_turn","content":[
                    {"type":"thinking","thinking":"fresh","signature":"native-signature"},
                    {"type":"redacted_thinking","data":"native-redacted"},
                    {"type":"server_tool_use","id":"hosted","name":"web_search","input":{}}]}"""
                2 -> """{"id":"next","stop_reason":"end_turn","content":[
                    {"type":"web_search_tool_result","tool_use_id":"hosted","content":[]},
                    {"type":"text","text":"done"}]}"""
                else -> error("unexpected continuation")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody()).build()
        }.build()
        val manager = ProviderManager(io, null) { _, _ -> error("not an account") }
        val setting = ProviderSetting.Claude(apiKey = "new")
        val output = buildJsonObject { put("text", "visible-hit"); put("encrypted_content", "old-opaque") }
        val server = UIMessagePart.ServerTool("old", "web_search", output = output, status = ServerToolStatus.COMPLETED,
            metadata = ServerToolMetadata(ServerToolProtocol.ANTHROPIC_MESSAGES,
                call = buildJsonObject { put("type", "server_tool_use"); put("id", "old"); put("input", "old-private-call") },
                result = buildJsonObject { put("type", "web_search_tool_result"); put("tool_use_id", "old"); put("content", output) },
            ).toMetadata())
        val old = sourced(setting.copy(apiKey = "old"), listOf(server, UIMessagePart.Text("answer")))
            .copy(annotations = listOf(UIMessageAnnotation.UrlCitation("Source", "https://source.example/")))
        val result = manager.getProviderByType(setting).generateText(setting, listOf(old, UIMessage.user("go")), params)
        assertEquals("done", result.message.toText())
        assertEquals(2, posted.size)
        for (body in posted) {
            assertTrue("visible-hit" in body && "source.example" in body && "Historical server tool evidence" in body)
            assertFalse("old-opaque" in body || "old-private-call" in body || "\"tool_use\"" in body)
        }
        assertTrue("native-signature" in posted.last() && "native-redacted" in posted.last() && "hosted" in posted.last())
    }

    @Test
    fun `source links follow only the visible downgraded range in a mixed reply`() = runTest {
        val a = ProviderSetting.OpenAI(apiKey = "one", useResponseApi = true)
        val b = a.copy(apiKey = "two")
        fun search(id: String) = UIMessagePart.ServerTool(id, "web_search", status = ServerToolStatus.COMPLETED,
            metadata = ServerToolMetadata(ServerToolProtocol.OPENAI_RESPONSES, call = buildJsonObject {
                put("type", "web_search_call"); put("id", id); put("status", "completed")
            }).toMetadata())
        val mixed = assistant.copy(parts = listOf(search("left"), search("right")), executionSegments = listOf(
            ExecutionSegment(0, 1, a.executionSource(params.model), noUserAnchor = true),
            ExecutionSegment(1, 2, b.executionSource(params.model), noUserAnchor = true),
        ), annotations = listOf(
            UIMessageAnnotation.UrlCitation("left source", "https://left.invalid", CitationScope(0, 1)),
            UIMessageAnnotation.UrlCitation("right source", "https://right.invalid", CitationScope(1, 2)),
            UIMessageAnnotation.UrlCitation("ambiguous", "https://unknown.invalid"),
        ))
        val tail = mixed.projectParts(listOf(mixed.parts.last())) { 1 }
        for (message in listOf(mixed, tail)) {
            val body = wire(a, StepRequest(listOf(message), params))
            assertTrue("right.invalid" in body && "left.invalid" !in body && "unknown.invalid" !in body)
        }
        val excluded = ContextHistory(listOf(mixed), ConversationContext(excludedMessages = setOf(mixed.id)))
        assertTrue(excluded.active.isEmpty())
    }

    @Test
    fun `interleaved parallel calls precede both results and foreign tool evidence earns only its own trim`() = runTest {
        val a = ProviderSetting.OpenAI(apiKey = "a", useResponseApi = true)
        val b = ProviderSetting.OpenAI(apiKey = "b", useResponseApi = true)
        fun call(id: String) = UIMessagePart.Tool(id, "lookup", "{}", listOf(UIMessagePart.Text("output-$id")), stepIndex = 1)
        val hosted = UIMessagePart.ServerTool("hosted", "search", output = JsonPrimitive("between"),
            status = ServerToolStatus.COMPLETED)
        val placeholder = UIMessagePart.Text("", metadata = GoogleThoughtMetadata("foreign").toMetadata())
        val mixed = sourced(a, listOf(call("first").copy(followingPartCount = 2), hosted, placeholder, call("second")))
        for (target in listOf(b, ProviderSetting.Claude(apiKey = "fixture"))) {
            val request = StepRequest(listOf(mixed), params)
            val measured = request.measure(target, meter = AppRequestMeter).step
            val projected = measured.messages.single()
            assertEquals(1, projected.getTools().first().followingPartCount)
            assertEquals(null, projected.executionSourceAt(1))
            assertEquals(3, projected.executionSegmentAt(2)?.originalIndex(2))
            val body = wire(target, measured)
            assertEquals(body, wire(target, request))
            val ordered = listOf("\"first\"", "between", "\"second\"", "output-first", "output-second").map { body.indexOf(it) }
            assertTrue(ordered.first() >= 0 && ordered.zipWithNext().all { it.first < it.second })
        }
        val largeCall = call("action").copy(output = listOf(UIMessagePart.Text("page".repeat(2000))))
        val original = listOf(UIMessage.user("go"), sourced(a, listOf(largeCall, call("recent").copy(stepIndex = 2))),
            UIMessage.user("more"))
        val history = ContextHistory(original, ConversationContext(policy = ConversationContextPolicy(keepRecentAgentSteps = 1)))
        val model = params.model.copy(abilities = emptyList())
        val plan = history.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY, b, model = model, meter = AppRequestMeter)
        val trim = plan.targets.single()
        suspend fun prepare(h: ContextHistory) = StepRequest(h.active.requestHistory(), params.copy(model = model)).measure(b, meter = AppRequestMeter)
        val before = prepare(history)
        val after = prepare(plan.candidate)
        assertEquals(trim.savedBytes, before.budget.bodyBytes - after.budget.bodyBytes)
        assertEquals(trim.savedTokens, (before.budget.inputTokens - after.budget.inputTokens).toLong())
        assertTrue("pagepage" in wire(b, before.step) && "pagepage" !in wire(b, after.step))
        assertTrue("ref=t:" in wire(b, after.step))
    }
}
