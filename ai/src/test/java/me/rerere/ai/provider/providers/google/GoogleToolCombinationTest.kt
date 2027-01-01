package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.ClientCompatRegistry
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.GoogleBuiltInToolCompatMode
import me.rerere.ai.provider.GoogleToolEncoding
import me.rerere.ai.provider.GoogleToolOptions
import me.rerere.ai.provider.GoogleToolPolicy
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.util.AndroidRequestFiles
import me.rerere.ai.util.json
import me.rerere.ai.util.measurementPayload
import me.rerere.ai.util.project
import me.rerere.ai.util.replayTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleToolCombinationTest {
    private val input = listOf(UIMessage.system("original instruction"), UIMessage.user("search and save"))
    private val mixed = TextGenerationParams(
        model = Model("demo", abilities = listOf(ModelAbility.TOOL)),
        tools = listOf(Tool("save_weather", "Save weather") { error("not invoked") }),
        builtInTools = setOf(BuiltInTools.Search),
        customHeaders = listOf(CustomHeader("USER-agent", "request"), CustomHeader("X-Scope", "test")),
    )
    private val search = mixed.copy(tools = emptyList())
    private val functions = mixed.copy(builtInTools = emptySet())
    private val snake = GoogleToolOptions(GoogleToolPolicy.NATIVE_MIXED, GoogleToolEncoding.SNAKE_CASE)

    @Test
    fun `only mixed declarations request native invocations and overrides cannot change the envelope`() = runTest {
        val wire = GoogleWire()
        val bad = listOf("toolConfig", "tool_config", "TOOL_CONFIG", "cachedContent", "cached_content", "tools",
            "contents", "input", "previous_interaction_id", "previousInteractionId", "systemInstruction", "system_instruction")
            .map { CustomBody(it, JsonPrimitive("injected")) }
        val anti = simulatedGoogle().copy(customHeaders = listOf(
            CustomHeader("user-agent", "channel"), CustomHeader("Authorization", "Bearer example"),
        ))
        val dsh = anti.copy(clientCompat = ClientCompatProfile.DSH, dshTools = snake)
        for (route in listOf(anti, dsh)) {
            for (selection in listOf(search, functions, mixed)) {
                val params = selection.copy(customBody = bad + CustomBody("extra", JsonPrimitive("kept")))
                val packet = wire.send(route, input, params)
                val request = packet.request
                val body = packet.body
                assertEquals("https://relay.example/v1beta/models/demo:generateContent", request.url.toString())
                assertEquals(listOf(ClientCompatRegistry.userAgentFor(route.clientCompat!!)), request.headers.values("User-Agent"))
                assertEquals("test", request.header("X-Scope"))
                assertEquals("Bearer example", request.header("Authorization"))
                assertEquals("fixture", request.header("x-goog-api-key"))
                assertFalse("injected" in body.toString())
                assertTrue("original instruction" in body.toString() && "search and save" in body.toString())
                assertEquals(JsonPrimitive("kept"), body["extra"])
                val tools = body.getValue("tools").jsonArray.map { it.jsonObject.keys.single() }
                val expected = buildList {
                    if (selection !== search) add("functionDeclarations")
                    if (selection !== functions) add("googleSearch")
                }
                assertEquals(expected, tools)
                assertEquals(selection === mixed && route === anti, "toolConfig" in body)
                assertEquals(selection === mixed && route === dsh, "tool_config" in body)
                val measured = StepRequest(input, params).measurementPayload(route.replayTarget(params))
                assertEquals("""{"extra":"kept"}""", measured.generationOptions)
                val declarations = body.filterKeys { it == "tools" || it == "toolConfig" || it == "tool_config" }
                assertEquals(JsonObject(declarations), json.parseToJsonElement(measured.schema))
            }
        }
    }

    @Test
    fun `ordinary encoding survives conflicting config without losing ordinary cached content`() = runTest {
        val wire = GoogleWire()
        val ordinary = simulatedGoogle().copy(clientCompat = ClientCompatProfile.NONE, useInteractionsApi = false)
        val params = mixed.copy(customBody = listOf(
            CustomBody("toolConfig", JsonPrimitive(false)), CustomBody("tool_config", JsonPrimitive(false)),
            CustomBody("cachedContent", JsonPrimitive("cache/ordinary")),
        ))
        for (route in listOf(ordinary, ordinary.copy(normalTools = snake))) {
            val packet = wire.send(route, input, params)
            assertEquals("request", packet.request.header("User-Agent"))
            val body = packet.body
            assertEquals(JsonPrimitive("cache/ordinary"), body["cachedContent"])
            val (config, flag) = if (route === ordinary) "toolConfig" to "includeServerSideToolInvocations"
                else "tool_config" to "include_server_side_tool_invocations"
            assertEquals(listOf(config), body.keys.filter { it == "toolConfig" || it == "tool_config" })
            assertEquals(JsonPrimitive(true), body.getValue(config).jsonObject[flag])
            val payload = StepRequest(input, params).measurementPayload(route.replayTarget(params))
            assertEquals("""{"cachedContent":"cache/ordinary"}""", payload.generationOptions)
        }
    }

    @Test
    fun `ordinary Google preserves function restrictions in JSON and SSE`() = runTest {
        checkRestrictions(ProviderSetting.Google(apiKey = "fixture"))
    }

    @Test
    fun `Vertex preserves function restrictions in JSON and SSE without opting into signatures`() = runTest {
        checkRestrictions(ProviderSetting.Google(apiKey = "fixture", vertexAI = true))
    }

    private suspend fun checkRestrictions(setting: ProviderSetting.Google) {
        val wire = GoogleWire()
        val configKeys = setOf("toolConfig", "tool_config")
        for (stream in listOf(false, true)) for (selection in listOf(functions, mixed)) {
            for (route in listOf(setting, setting.copy(normalTools = snake))) {
                val base = wire.send(route, input, selection, stream)
                val cost = StepRequest(input, selection).measurementPayload(route.replayTarget(selection))
                    .bodyBytes(AndroidRequestFiles, exact = true)
                val managed = when {
                    selection === functions -> null
                    route.normalTools == snake -> "tool_config"
                    route.vertexAI -> null
                    else -> "toolConfig"
                }
                for (key in configKeys) {
                    val calling = if (key == "toolConfig") "functionCallingConfig" else "function_calling_config"
                    val restriction = json.parseToJsonElement("""{"mode":"NONE"}""")
                    val params = selection.copy(customBody = listOf(
                        CustomBody(key, json.parseToJsonElement("""{"$calling":$restriction,"includeServerSideToolInvocations":false}""")),
                        CustomBody(key, json.parseToJsonElement("""{"retrievalConfig":{"languageCode":"zh"},"include_server_side_tool_invocations":true}""")),
                        CustomBody(if (key == "toolConfig") "tool_config" else "toolConfig", JsonPrimitive(false)),
                    ))
                    val packet = wire.send(route, input, params, stream)
                    assertEquals(base.request.url, packet.request.url)
                    assertEquals(stream, packet.request.url.encodedPath.endsWith(":streamGenerateContent"))
                    assertEquals(route.vertexAI, packet.request.url.host == "aiplatform.googleapis.com")
                    val body = packet.body
                    assertEquals(base.body["tools"], body["tools"])
                    assertEquals(setOf(managed ?: key), body.keys.intersect(configKeys))
                    val config = body.getValue(managed ?: key).jsonObject
                    assertEquals(restriction, config[calling])
                    assertEquals(JsonPrimitive("zh"), config.getValue("retrievalConfig").jsonObject["languageCode"])
                    val flags = config - calling - "retrievalConfig"
                    assertEquals(when (managed) {
                        "toolConfig" -> mapOf("includeServerSideToolInvocations" to JsonPrimitive(true))
                        "tool_config" -> mapOf("include_server_side_tool_invocations" to JsonPrimitive(true))
                        else -> emptyMap()
                    }, flags)
                    val payload = StepRequest(input, params).measurementPayload(route.replayTarget(params))
                    assertEquals(JsonObject(body.filterKeys { it == "tools" || it in configKeys }), json.parseToJsonElement(payload.schema))
                    assertTrue(payload.generationOptions.isEmpty())
                    assertEquals(packet.bytes - base.bytes, payload.bodyBytes(AndroidRequestFiles, exact = true) - cost)
                }
            }
        }
    }

    @Test
    fun `both config aliases contribute to one allowlist without enabling invocations or overriding history`() = runTest {
        val wire = GoogleWire()
        val route = simulatedGoogle()
        val params = functions.copy(customBody = listOf(
            CustomBody("tool_config", json.parseToJsonElement("""{
                "function_calling_config":{"mode":"ANY"}, "include_server_side_tool_invocations":true,
                "retrievalConfig":{"latLng":{"latitude":31.2}}
            }""")),
            CustomBody("toolConfig", json.parseToJsonElement("""{
                "functionCallingConfig":{"allowedFunctionNames":["save_weather"]}, "INCLUDESERVERSIDETOOLINVOCATIONS":true,
                "retrievalConfig":{"latLng":{"longitude":121.5}}
            }""")),
            CustomBody("cachedContent", JsonPrimitive("foreign")), CustomBody("contents", JsonPrimitive("foreign")),
        ))
        val expected = json.parseToJsonElement("""{
            "function_calling_config":{"mode":"ANY","allowedFunctionNames":["save_weather"]},
            "retrievalConfig":{"latLng":{"latitude":31.2,"longitude":121.5}}
        }""")
        val body = wire.send(route, input, params).body
        assertEquals(expected, body["tool_config"])
        assertFalse("toolConfig" in body || "foreign" in body.toString())
        val view = StepRequest(input, params).measurementPayload(route.replayTarget(params))
        assertEquals(expected, json.parseToJsonElement(view.schema).jsonObject["tool_config"])
        assertTrue(view.generationOptions.isEmpty())
    }

    @Test
    fun `an ambiguous or unrepresentable function constraint fails before sending instead of relaxing it`() = runTest {
        val wire = GoogleWire()
        val route = ProviderSetting.Google(apiKey = "fixture")
        fun camel(fields: String) = CustomBody("toolConfig", json.parseToJsonElement("""{"functionCallingConfig":$fields}"""))
        fun snake(fields: String) = CustomBody("tool_config", json.parseToJsonElement("""{"function_calling_config":$fields}"""))
        val none = camel("""{"mode":"NONE"}""")
        val cases = listOf(
            route to listOf(none, snake("""{"mode":"AUTO"}""")),
            route to listOf(none, camel("null")),
            route to listOf(camel("""{"mode":"ANY","allowedFunctionNames":["save_weather"]}"""),
                snake("""{"allowed_function_names":[]}""")),
            route.copy(useInteractionsApi = true) to listOf(none),
        )
        for ((target, overrides) in cases) {
            val params = functions.copy(customBody = overrides)
            val measured = runCatching { StepRequest(input, params).measurementPayload(target.replayTarget(params)) }
            assertTrue(measured.exceptionOrNull() is IllegalArgumentException)
            for (stream in listOf(false, true)) {
                val failed = runCatching { wire.send(target, input, params, stream) }.exceptionOrNull()
                assertTrue(failed is IllegalArgumentException)
                assertEquals(measured.exceptionOrNull()?.message, failed?.message)
            }
        }
        assertTrue(wire.packets.isEmpty())
    }

    @Test
    fun `incompatible declarations fail measurement and dispatch without silently choosing a winner`() = runTest {
        val wire = GoogleWire()
        val dsh = simulatedGoogle().copy(clientCompat = ClientCompatProfile.DSH)
        val separate = GoogleToolOptions(GoogleToolPolicy.SEPARATE_REQUEST)
        for (route in listOf(dsh, dsh.copy(dshTools = separate), ProviderSetting.Google(gatewayCompatibility = true),
            ProviderSetting.Google(useInteractionsApi = true, normalTools = separate))) {
            val measured = runCatching { StepRequest(input, mixed).measurementPayload(route.replayTarget(mixed)) }
            assertTrue(measured.exceptionOrNull() is IllegalArgumentException)
            for (stream in listOf(false, true)) {
                val failed = runCatching { wire.send(route, input, mixed, stream) }.exceptionOrNull()
                assertTrue(failed is IllegalArgumentException)
                assertEquals(measured.exceptionOrNull()?.message, failed?.message)
            }
        }
        assertTrue(wire.packets.isEmpty())
        for (valid in listOf(search, functions)) {
            val body = wire.send(dsh, input, valid).body
            assertEquals(1, body.getValue("tools").jsonArray.size)
            assertFalse("toolConfig" in body || "tool_config" in body)
        }
    }

    @Test
    fun `turning simulation off restores ordinary Interactions and its stateless flat declarations`() = runTest {
        val wire = GoogleWire()
        val route = simulatedGoogle().copy(clientCompat = ClientCompatProfile.NONE, gatewayCompatibility = true,
            builtInToolCompatMode = GoogleBuiltInToolCompatMode.PREFER_FUNCTION_TOOLS)
        val params = mixed.copy(customBody = listOf(CustomBody("store", JsonPrimitive(true)),
            CustomBody("previousInteractionId", JsonPrimitive("foreign")), CustomBody("tool_config", JsonPrimitive("foreign"))))
        val packet = wire.send(route, input, params)
        assertEquals("/v1beta/interactions", packet.request.url.encodedPath)
        assertEquals("request", packet.request.header("User-Agent"))
        assertEquals(JsonPrimitive(false), packet.body["store"])
        assertTrue("input" in packet.body && "contents" !in packet.body)
        assertFalse("foreign" in packet.body.toString() || "toolConfig" in packet.body)
        val tools = packet.body.getValue("tools").jsonArray
        assertEquals(listOf(JsonPrimitive("function"), JsonPrimitive("google_search")), tools.map { it.jsonObject["type"] })
        val measured = StepRequest(input, params).measurementPayload(route.replayTarget(params))
        assertTrue(measured.generationOptions.isEmpty())
        assertEquals(tools, json.parseToJsonElement(measured.schema).jsonObject["tools"])
    }

    @Test
    fun `search only after a mixed turn keeps paired history or evidence without offering an old function`() = runTest {
        val route = simulatedGoogle()
        val round = mixedRound(route, stream = true)
        val history = listOf(round.second.messages.first(), round.reply, UIMessage.user("just search now"))
        val original = json.encodeToString(history)
        val params = round.second.params.copy(tools = emptyList())
        val compatible = route.replayTarget(params).project(history)
        val conservative = route.copy(antigravityTools = null)
        val wire = GoogleWire()
        // Even a previously projected history must pass the new connection's replay policy.
        for (target in listOf(route, conservative)) {
            val packet = wire.send(target, compatible, params)
            val body = packet.body
            assertEquals(setOf("googleSearch"), body.getValue("tools").jsonArray.single().jsonObject.keys)
            assertFalse("toolConfig" in body || "tool_config" in body)
            val contents = body.getValue("contents").jsonArray
            val parts = contents.flatMap { it.jsonObject.getValue("parts").jsonArray }.map { it.jsonObject }
            val call = parts.single { "functionCall" in it }.getValue("functionCall").jsonObject
            val response = parts.single { "functionResponse" in it }.getValue("functionResponse").jsonObject
            assertEquals(JsonPrimitive("local-1"), call["id"])
            assertEquals(call["id"], response["id"])
            assertTrue("saved-once" in response.toString())
            assertEquals(target === route, parts.any { "toolCall" in it })
            assertEquals(target === route, parts.any { "toolResponse" in it })
            assertEquals(target === route, "private-query" in contents.toString())
            assertTrue("verified-weather" in contents.toString())
            if (target === conservative) assertTrue("https://docs.example/ref" in contents.toString())
            val view = StepRequest(compatible, params).measurementPayload(target.replayTarget(params))
            assertFalse("save_weather" in view.schema)
            assertEquals(target === route, view.messages.any { row -> row.parts.any { it is UIMessagePart.ServerTool } })
        }
        // If this model cannot express functions at all, the entire batch becomes readable evidence.
        val noFunctions = params.copy(model = params.model.copy(abilities = emptyList()))
        val body = wire.send(route, compatible, noFunctions).body.toString()
        assertTrue("Historical tool evidence" in body && "saved-once" in body && "verified-weather" in body)
        assertFalse("functionCall" in body || "functionResponse" in body || "private-query" in body)
        assertEquals(original, json.encodeToString(history))
        assertEquals(3, wire.packets.size)
    }

    @Test
    fun `real local result follows the signed search pair in the second request in both transports`() = runTest {
        val anti = simulatedGoogle()
        val dsh = anti.copy(clientCompat = ClientCompatProfile.DSH, dshTools = snake)
        for (stream in listOf(false, true)) for (route in listOf(anti, dsh)) {
            val round = mixedRound(route, stream)
            val method = if (stream) "streamGenerateContent?alt=sse" else "generateContent"
            for (packet in round.packets) {
                assertEquals("https://relay.example/v1beta/models/demo:$method", packet.request.url.toString())
                assertEquals(ClientCompatRegistry.userAgentFor(route.clientCompat!!), packet.request.header("User-Agent"))
                assertEquals(2, packet.body.getValue("tools").jsonArray.size)
                val (config, flag) = if (route === anti) "toolConfig" to "includeServerSideToolInvocations"
                    else "tool_config" to "include_server_side_tool_invocations"
                assertEquals(JsonPrimitive(true), packet.body.getValue(config).jsonObject[flag])
            }
            val assistant = round.second.messages.last()
            val server = assistant.parts.filterIsInstance<UIMessagePart.ServerTool>().single()
            assertEquals(ServerToolStatus.COMPLETED, server.status)
            assertEquals("server-1", server.toolCallId)
            val meta = checkNotNull(server.metadataAs<ServerToolMetadata>())
            assertEquals(ServerToolProtocol.GOOGLE_GENERATE_CONTENT, meta.protocol)
            assertEquals(1, assistant.annotations.size)
            val contents = round.packets.last().body.getValue("contents").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "model", "user"), contents.map { (it["role"] as JsonPrimitive).content })
            val parts = contents[1].getValue("parts").jsonArray.map { it.jsonObject }
            assertEquals(3, parts.size)
            assertEquals(meta.call, parts[0])
            assertEquals(meta.result, parts[1])
            assertEquals(JsonPrimitive("server-1"), parts[0].getValue("toolCall").jsonObject["id"])
            assertEquals(JsonPrimitive("server-1"), parts[1].getValue("toolResponse").jsonObject["id"])
            assertEquals(JsonPrimitive("local-1"), parts[2].getValue("functionCall").jsonObject["id"])
            assertEquals(listOf("call-signed", "response-signed", "local-signed"),
                parts.map { (it.getValue("thoughtSignature") as JsonPrimitive).content })
            val response = contents[2].getValue("parts").jsonArray.single().jsonObject.getValue("functionResponse").jsonObject
            assertEquals(JsonPrimitive("local-1"), response["id"])
            assertTrue("saved-once" in response.toString())
        }
    }
}
