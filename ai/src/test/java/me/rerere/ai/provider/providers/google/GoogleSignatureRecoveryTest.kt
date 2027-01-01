package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.GoogleBuiltInToolCompatMode
import me.rerere.ai.provider.GoogleCrossChannelThoughtPolicy
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.GoogleInteractionsMetadata
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.prepareForResume
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.hasGoogleThoughtSignatures
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.projectParts
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.json
import me.rerere.ai.util.measurementPayload
import me.rerere.ai.util.renderHistoryTrim
import me.rerere.ai.util.replayTarget
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic values only: never commit service-account credentials or captured signatures. */
class GoogleSignatureRecoveryTest {
    private val provider = GoogleProvider(OkHttpClient())
    private val vertex = ProviderSetting.Google(
        vertexAI = true, useServiceAccount = true, projectId = "test-project", location = "global",
    )
    private val model = Model(
        modelId = "gemini-4-hydrogen", abilities = listOf(ModelAbility.REASONING, ModelAbility.TOOL),
    )
    private val origin = vertex.thoughtSignatureOrigin()

    private fun metadata(signature: String? = null, signatureOnly: Boolean? = null) =
        GoogleThoughtMetadata(signature, origin, signatureOnly = signatureOnly).toMetadata()

    private fun build(
        messages: List<UIMessage>,
        setting: ProviderSetting.Google = vertex,
        params: TextGenerationParams = TextGenerationParams(model = model),
    ): JsonObject = provider.buildCompletionRequestBody(messages, GoogleRequestOptions(setting, params))

    private fun modelParts(body: JsonObject): List<JsonObject> = body["contents"]!!.jsonArray
        .map { it.jsonObject }.filter { it["role"]?.jsonPrimitive?.content == "model" }
        .flatMap { it["parts"]!!.jsonArray }.map { it.jsonObject }

    private fun decode(vararg batches: String): UIMessage {
        val decoder = GoogleStreamDecoder("test-response", model.modelId, origin)
        val handler = StreamChunkHandler(model)
        var messages = listOf(UIMessage.user("question"))
        batches.forEach { parts ->
            val event = SseEvent(data = """{"candidates":[{"content":{"role":"model","parts":$parts}}]}""")
            decoder.accept(event).chunks.forEach { messages = handler.handle(messages, it) }
        }
        decoder.onClosed().forEach { messages = handler.handle(messages, it) }
        return messages.last()
    }

    @Test
    fun `candidate grounding adds only annotations without disturbing signed parts tools or usage`() {
        val url = "https://docs.invalid/source"
        val grounding = """, "groundingMetadata":{"groundingChunks":[{"web":{"uri":"$url","title":"  "}},{"web":{"title":"no URI"}}]}"""
        fun decodeTail(fields: String): List<StreamChunk> {
            val decoder = GoogleStreamDecoder("id", model.modelId, origin)
            val first = SseEvent(data = """{"candidates":[{"index":0,"content":{"parts":[
                {"text":"hello"},{"thoughtSignature":"sig"},{"functionCall":{"name":"read","args":{}},"thoughtSignature":"call"}
            ]}}]}""")
            val tail = SseEvent(data = """{"candidates":[{"index":0,"finishReason":"STOP"$fields}],
                "usageMetadata":{"promptTokenCount":15,"candidatesTokenCount":3}}""")
            return decoder.accept(first).chunks + decoder.accept(tail).chunks + decoder.onClosed()
        }
        val plain = decodeTail("")
        val split = decodeTail(grounding)
        assertEquals(plain, split.filterNot { it is StreamChunk.Annotations })
        assertEquals(decodeTail(""", "content":{}$grounding"""), split)
        assertEquals(listOf(UIMessageAnnotation.UrlCitation(url, url)), split.filterIsInstance<StreamChunk.Annotations>().single().annotations)
    }

    @Test
    fun `EOF after a function call is not a protocol completion without finish reason`() {
        fun decodeFinish(ending: String): Boolean {
            val decoder = GoogleStreamDecoder("id", model.modelId, origin)
            decoder.accept(SseEvent(data = """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"noop","args":{}}}]}$ending}]}"""))
            return decoder.onClosed().filterIsInstance<me.rerere.ai.ui.StreamChunk.Finish>().single().protocolCompleted
        }
        assertFalse(decodeFinish(""))
        assertTrue(decodeFinish(""","finishReason":"STOP""""))
    }

    @Test
    fun `resumed parallel and sequential calls preserve signed part placement on wire`() {
        fun call(id: String, step: Int, tail: Int = 0) = UIMessagePart.Tool(id, id, "{}",
            output = listOf(UIMessagePart.Text("ok")), metadata = metadata("sig-$id"),
            stepIndex = step, followingPartCount = tail)
        val signedTail = UIMessagePart.Text("", metadata("tail", signatureOnly = true))
        val message = UIMessage.assistant("").copy(parts = listOf(call("a", 1), call("b", 1, 1),
            signedTail, call("c", 2), UIMessagePart.Text("draft")), committedPartCount = 4,
            stopReason = AssistantStopReason.ERROR)
        val saved = json.decodeFromString<UIMessage>(json.encodeToString(message))
        val contents = build(listOf(UIMessage.user("question"), checkNotNull(saved.prepareForResume())))["contents"]!!.jsonArray
        assertEquals(listOf("user", "model", "user", "model", "user"), contents.map { it.jsonObject["role"]!!.jsonPrimitive.content })
        val first = contents[1].jsonObject["parts"]!!.jsonArray
        assertEquals(3, first.size)
        assertEquals(setOf("thoughtSignature"), first[2].jsonObject.keys)
        assertEquals("tail", first[2].jsonObject["thoughtSignature"]!!.jsonPrimitive.content)
        assertEquals(2, contents[2].jsonObject["parts"]!!.jsonArray.size)
        assertEquals("sig-c", contents[3].jsonObject["parts"]!!.jsonArray.single().jsonObject["thoughtSignature"]!!.jsonPrimitive.content)
    }

    @Test
    fun `trimmed parallel results retain signed calls and their protocol tail on wire`() {
        val marked = buildJsonObject { put("trimmed", true) }
        val first = UIMessagePart.Tool("a", "read", "{\"offset\":2}", stepIndex = 1,
            metadata = JsonObject(metadata("first") + marked), output = listOf(UIMessagePart.Text("long output")))
        val second = first.copy(toolCallId = "b", metadata = marked, followingPartCount = 1)
        val tail = UIMessagePart.Text("", metadata("tail", signatureOnly = true))
        val old = UIMessage.assistant("").copy(parts = listOf(first, second, tail))
        val sent = old.renderHistoryTrim({ "t:${(it as UIMessagePart.Tool).toolCallId}" })
        fun contents(reply: UIMessage) = build(listOf(UIMessage.user("q"), reply))["contents"]!!.jsonArray
        val body = contents(sent)
        assertEquals(contents(old)[1], body[1])
        val responses = body[2].jsonObject["parts"]!!.jsonArray.map { it.jsonObject["functionResponse"]!!.jsonObject }
        assertEquals(listOf("a", "b"), responses.map { it["id"]!!.jsonPrimitive.content })
        assertTrue(responses[0].toString().contains("ref=t:a"))
        assertTrue(responses[1].toString().contains("ref=t:b"))
        assertFalse(body.toString().contains("long output"))
    }

    @Test
    fun `Vertex standard mode keeps both tools without requesting server invocation signatures`() = runTest {
        val params = TextGenerationParams(
            model = model, builtInTools = setOf(BuiltInTools.Search),
            tools = listOf(Tool(name = "noop", description = "test", execute = { error("Must not execute") })),
        )
        val route = vertex.copy(apiKey = "fixture", useServiceAccount = false, useInteractionsApi = true,
            clientCompat = ClientCompatProfile.DSH)
        val wire = GoogleWire()
        val messages = listOf(UIMessage.user("question"))
        val first = wire.send(route, messages, params)
        assertEquals("aiplatform.googleapis.com", first.request.url.host)
        assertEquals("/v1/publishers/google/models/${model.modelId}:generateContent", first.request.url.encodedPath)
        assertNull(first.request.header("User-Agent"))
        assertFalse("toolConfig" in first.body || "tool_config" in first.body)
        assertEquals(2, first.body.getValue("tools").jsonArray.size)
        val prefer = route.copy(builtInToolCompatMode = GoogleBuiltInToolCompatMode.PREFER_FUNCTION_TOOLS)
        assertTrue(runCatching { wire.send(prefer, messages, params) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(1, wire.packets.size)
    }

    @Test
    fun `foreign channel ignored signatures and partial siblings never regain native search blocks`() = runTest {
        val route = simulatedGoogle()
        val wire = GoogleWire()
        for (stream in listOf(true, false)) {
            val step = mixedRound(route, stream, parallel = true).second
            val assistant = step.messages.last()
            val original = json.encodeToString(step.messages)
            val partial = assistant.projectParts(assistant.parts.dropLast(1)) { it }
            assertTrue(partial.partialToolSteps.isNotEmpty())
            val cases = listOf(
                route.copy(apiKey = "other-tenant") to assistant,
                route to assistant.copy(ignoreGoogleThoughtSignatures = true),
                route to partial,
            )
            for ((target, reply) in cases) {
                val input = step.copy(messages = step.messages.dropLast(1) + reply)
                val view = input.measurementPayload(target.replayTarget(step.params))
                assertFalse(view.messages.last().parts.any { it is UIMessagePart.ServerTool })
                val body = wire.send(target, input.messages, step.params, stream).body
                val contents = body.getValue("contents").toString()
                assertFalse("toolCall" in contents || "toolResponse" in contents || "private-query" in contents)
                assertFalse("call-signed" in contents || "response-signed" in contents || "local-signed" in contents)
                assertTrue("verified-weather" in contents && "saved-once" in contents)
                if (reply === partial) {
                    assertFalse("functionCall" in contents || "functionResponse" in contents)
                    assertTrue("Historical tool evidence" in contents)
                } else {
                    val rows = body.getValue("contents").jsonArray.map { it.jsonObject }
                    assertEquals(listOf("user", "model", "user"), rows.map { it.getValue("role").jsonPrimitive.content })
                    val evidence = modelParts(body).first().getValue("text").jsonPrimitive.content
                    assertTrue("https://docs.example/ref" in evidence && "verified-weather" in evidence)
                    val calls = modelParts(body).mapNotNull { it["functionCall"]?.jsonObject?.get("id") }
                    val results = rows.last().getValue("parts").jsonArray
                    assertEquals(listOf(JsonPrimitive("local-1"), JsonPrimitive("local-2")), calls)
                    assertEquals(calls, results.map { it.jsonObject.getValue("functionResponse").jsonObject["id"] })
                }
                assertEquals(original, json.encodeToString(step.messages))
            }
            val restored = wire.send(route, step.messages, step.params, stream).body.toString()
            assertTrue("call-signed" in restored && "response-signed" in restored && "local-signed" in restored)
        }
    }

    @Test
    fun `a missing or mismatched search half is evidence not a replayable server pair`() = runTest {
        val route = simulatedGoogle()
        val step = mixedRound(route, stream = false).second
        val assistant = step.messages.last()
        val server = assistant.parts.first() as UIMessagePart.ServerTool
        val meta = checkNotNull(server.metadataAs<ServerToolMetadata>())
        val result = checkNotNull(meta.result)
        val wire = GoogleWire()
        for (bad in listOf(meta.copy(result = null), meta.copy(call = null),
            meta.copy(result = json.parseToJsonElement(result.toString().replace("server-1", "other")).jsonObject),
            meta.copy(result = json.parseToJsonElement(result.toString().replace("GOOGLE_SEARCH_WEB", "OTHER")).jsonObject))) {
            val damaged = assistant.copy(parts = listOf(server.copy(metadata = bad.toMetadata())) + assistant.parts.drop(1))
            val body = wire.send(route, step.messages.dropLast(1) + damaged, step.params).body.toString()
            assertFalse("toolCall" in body || "toolResponse" in body || "private-query" in body)
            assertTrue("Historical server tool evidence" in body && "verified-weather" in body)
        }
    }

    @Test
    fun `unsigned thought chunks retain response provenance and same-channel thought flag`() {
        val reply = decode(
            """[{"text":"summary A","thought":true}]""",
            """[{"text":" and B","thought":true}]""",
            """[{"text":"answer"},{"text":"","thoughtSignature":"FINAL"}]""",
        )
        val thought = reply.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals(origin, thought.metadataAs<GoogleThoughtMetadata>()?.signatureOrigin)
        assertNull(thought.metadataAs<GoogleThoughtMetadata>()?.thoughtSignature)
        val parts = modelParts(build(listOf(UIMessage.user("q"), reply)))
        assertEquals("summary A and B", parts[0]["text"]!!.jsonPrimitive.content)
        assertTrue(parts[0]["thought"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `bare signature and explicit empty text signature retain different wire shapes`() {
        val reply = decode(
            """[{"text":"answer","thoughtSignature":"SIG_0"},{"thoughtSignature":"OPAQUE"},{"text":"","thoughtSignature":"FINAL"}]"""
        )
        val saved = json.decodeFromString<UIMessage>(json.encodeToString(reply))
        val parts = modelParts(build(listOf(UIMessage.user("q"), saved)))
        assertEquals(3, parts.size)
        assertEquals(setOf("thoughtSignature"), parts[1].keys)
        assertEquals(setOf("text", "thoughtSignature"), parts[2].keys)
        assertEquals("", parts[2]["text"]!!.jsonPrimitive.content)
        assertEquals(true, saved.parts[1].metadataAs<GoogleThoughtMetadata>()?.signatureOnly)
        assertEquals(null, saved.parts[2].metadataAs<GoogleThoughtMetadata>()?.signatureOnly)
    }

    @Test
    fun `legacy signature shape stays backward compatible`() {
        val reply = UIMessage.assistant("answer").copy(parts = listOf(
            UIMessagePart.Text("answer"), UIMessagePart.Text("", metadata("LEGACY")),
        ))
        val part = modelParts(build(listOf(UIMessage.user("q"), reply))).last()
        assertEquals("", part["text"]!!.jsonPrimitive.content)
        assertEquals("LEGACY", part["thoughtSignature"]!!.jsonPrimitive.content)
    }

    @Test
    fun `different signed text parts never coalesce or overwrite signatures`() {
        val reply = decode(
            """[{"text":"unsigned"}]""",
            """[{"text":"A","thoughtSignature":"SIG_A"},{"text":"B","thoughtSignature":"SIG_B"}]""",
            """[{"text":"tail"}]""",
        )
        val texts = reply.parts.filterIsInstance<UIMessagePart.Text>()
        assertEquals(listOf("unsigned", "A", "B", "tail"), texts.map { it.text })
        assertEquals(listOf(null, "SIG_A", "SIG_B", null), texts.map { it.metadataAs<GoogleThoughtMetadata>()?.thoughtSignature })
    }

    @Test
    fun `different signed thought parts never coalesce`() {
        val reply = decode("""[{"text":"A","thought":true,"thoughtSignature":"SIG_A"},{"text":"B","thought":true,"thoughtSignature":"SIG_B"}]""")
        val thoughts = reply.parts.filterIsInstance<UIMessagePart.Reasoning>()
        assertEquals(listOf("A", "B"), thoughts.map { it.reasoning })
        assertEquals(listOf("SIG_A", "SIG_B"), thoughts.map { it.metadataAs<GoogleThoughtMetadata>()?.thoughtSignature })
    }

    @Test
    fun `non-stream result does not merge unsigned text into signed text`() {
        val incoming = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("signed", metadata("SIG"))))
        val result = listOf(UIMessage.assistant("unsigned")).handleTextGenerationResult(
            TextGenerationResult("result", model.modelId, incoming), model,
        ).last()
        assertEquals(listOf("unsigned", "signed"), result.parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
    }

    @Test
    fun `unknown signed payload must not be silently downgraded to a pure signature`() {
        val reply = decode("""[{"futurePayload":{"value":"keep me"},"thoughtSignature":"SIG"}]""")
        assertTrue(reply.parts.isEmpty())
    }

    private fun affectedReply(): UIMessage = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
        UIMessagePart.Reasoning("summary A"),
        UIMessagePart.Text("", metadata("BAD_A")),
        UIMessagePart.Text("", metadata("BAD_B")),
        UIMessagePart.Reasoning("summary B"),
        UIMessagePart.Text("answer"),
        UIMessagePart.Text("", metadata("FINAL")),
    )).finishReasoning()

    @Test
    fun `single-reply recovery overrides passthrough and is reversible without deleting parts`() {
        val original = affectedReply()
        val setting = vertex.copy(crossChannelThoughtPolicy = GoogleCrossChannelThoughtPolicy.PASSTHROUGH)
        val ignored = original.copy(ignoreGoogleThoughtSignatures = true)
        val saved = json.decodeFromString<UIMessage>(json.encodeToString(ignored))
        assertTrue(saved.ignoreGoogleThoughtSignatures)
        assertEquals(original.parts, saved.parts)
        val parts = modelParts(build(listOf(UIMessage.user("q"), saved), setting))
        assertEquals(3, parts.size)
        assertTrue(parts.all { it.keys == setOf("text") })
        assertTrue(parts[0]["text"]!!.jsonPrimitive.content.contains("summary A"))
        assertEquals("answer", parts.last()["text"]!!.jsonPrimitive.content)
        assertEquals(
            build(listOf(UIMessage.user("q"), original), setting),
            build(listOf(UIMessage.user("q"), saved.copy(ignoreGoogleThoughtSignatures = false)), setting),
        )
        assertFalse(json.decodeFromString<UIMessage>("""{"role":"assistant","parts":[{"type":"text","text":"old"}]}""").ignoreGoogleThoughtSignatures)
    }

    @Test
    fun `recovery does not strip another reply signatures`() {
        val first = affectedReply().copy(ignoreGoogleThoughtSignatures = true)
        val second = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("good", metadata("OTHER"))))
        val parts = modelParts(build(listOf(UIMessage.user("q"), first, UIMessage.user("next"), second)))
        assertEquals(listOf("OTHER"), parts.mapNotNull { it["thoughtSignature"]?.jsonPrimitive?.content })
    }

    @Test
    fun `recovery preserves function call result pairs and uses Google bypass only for the batch leader`() {
        val tools = listOf("one", "two").map { name -> UIMessagePart.Tool(
            toolCallId = "id-$name", toolName = name, input = "{}", output = listOf(UIMessagePart.Text("done")), metadata = metadata("SIG_$name"),
        ) }
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = tools, ignoreGoogleThoughtSignatures = true)
        val body = build(listOf(UIMessage.user("q"), reply))
        val calls = modelParts(body)
        assertEquals("skip_thought_signature_validator", calls[0]["thoughtSignature"]!!.jsonPrimitive.content)
        assertFalse(calls[1].containsKey("thoughtSignature"))
        val responses = body["contents"]!!.jsonArray.flatMap { it.jsonObject["parts"]!!.jsonArray }
            .mapNotNull { it.jsonObject["functionResponse"]?.jsonObject }
        assertEquals(listOf("id-one", "id-two"), responses.map { it["id"]!!.jsonPrimitive.content })
        assertEquals(listOf("SIG_one", "SIG_two"), tools.map { it.metadataAs<GoogleThoughtMetadata>()?.thoughtSignature })
    }

    @Test
    fun `recovery renders signed server tool results as text without replaying incomplete native blocks`() {
        val tool = UIMessagePart.ServerTool(
            toolCallId = "search", toolName = "google_search", status = ServerToolStatus.COMPLETED,
            output = JsonPrimitive("search result"),
            metadata = ServerToolMetadata(
                protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT,
                call = buildJsonObject { put("thoughtSignature", "SERVER_SIG"); put("toolCall", buildJsonObject {}) },
                signatureOrigin = origin,
            ).toMetadata(),
        )
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool), ignoreGoogleThoughtSignatures = true)
        assertTrue(reply.hasGoogleThoughtSignatures())
        val body = build(listOf(UIMessage.user("q"), reply))
        assertFalse(body.toString().contains("SERVER_SIG"))
        assertFalse(body.toString().contains("toolCall"))
        assertTrue(body.toString().contains("search result"))
        assertTrue(tool.metadataAs<ServerToolMetadata>()!!.call!!.containsKey("thoughtSignature"))
    }

    @Test
    fun `Interactions recovery keeps readable thoughts and strips signatures without a Google sentinel`() {
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Reasoning("summary", metadata = GoogleInteractionsMetadata("INT_SIG").toMetadata()),
            UIMessagePart.Tool("call", "noop", "{}", output = listOf(UIMessagePart.Text("done")), metadata = GoogleInteractionsMetadata("TOOL_SIG").toMetadata()),
            UIMessagePart.Text("answer"),
        ), ignoreGoogleThoughtSignatures = true)
        val body = InteractionsAPI(OkHttpClient()).buildRequestBody(
            listOf(UIMessage.user("q"), reply),
            GoogleRequestOptions(vertex.copy(useInteractionsApi = true), TextGenerationParams(model)), stream = true,
        )
        assertTrue(body.toString().contains("summary"))
        assertTrue(body.toString().contains("function_result"))
        assertFalse(body.toString().contains("INT_SIG"))
        assertFalse(body.toString().contains("TOOL_SIG"))
        assertFalse(body.toString().contains("skip_thought_signature_validator"))
    }

    @Test
    fun `recovery eligibility is Google-specific and assistant-only`() {
        assertFalse(UIMessage.assistant("plain").hasGoogleThoughtSignatures())
        val part = UIMessagePart.Reasoning("thinking", metadata = ClaudeReasoningMetadata("CLAUDE_SIG").toMetadata())
        assertFalse(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(part)).hasGoogleThoughtSignatures())
        assertTrue(affectedReply().hasGoogleThoughtSignatures())
        assertFalse(affectedReply().copy(role = MessageRole.USER).hasGoogleThoughtSignatures())
    }
}
