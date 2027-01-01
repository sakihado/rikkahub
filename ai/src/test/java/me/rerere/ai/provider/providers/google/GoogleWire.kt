package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.GoogleToolOptions
import me.rerere.ai.provider.GoogleToolPolicy
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.AndroidRequestFiles
import me.rerere.ai.util.json
import me.rerere.ai.util.measurementPayload
import me.rerere.ai.util.project
import me.rerere.ai.util.replayTarget
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals

/** Only the HTTP peer is scripted. No request builder, protocol selection or decoded parts in the fixture. */
internal class GoogleWire(private val firstReply: List<String> = emptyList()) {
    class Packet(val request: Request, val bytes: Long, val body: JsonObject)
    val packets = mutableListOf<Packet>()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val buffer = Buffer().also { request.body!!.writeTo(it) }
        packets += Packet(request, buffer.size, json.parseToJsonElement(buffer.readUtf8()).jsonObject)
        val path = request.url.encodedPath
        val stream = path.endsWith(":streamGenerateContent")
        val parts = firstReply.takeIf { packets.size == 1 && it.isNotEmpty() } ?: listOf("""{"text":"done"}""")
        fun candidate(content: String, last: Boolean): String {
            val stop = if (last) ""","finishReason":"STOP"""" else ""
            val source = if (last && parts === firstReply)
                ""","groundingMetadata":{"groundingChunks":[{"web":{"uri":"https://docs.example/ref","title":"Reference"}}]}""" else ""
            return """{"candidates":[{"content":{"role":"model","parts":[$content]}$source$stop}]}"""
        }
        val response = when {
            path.endsWith("/interactions") -> """{"id":"fixture","status":"completed","steps":[]}"""
            stream -> parts.mapIndexed { i, part -> "data: ${candidate(part, i == parts.lastIndex)}\n\n" }.joinToString("")
            else -> candidate(parts.joinToString(","), true)
        }
        val type = if (stream) "text/event-stream" else "application/json"
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(response.toResponseBody(type.toMediaType())).build()
    }.build()
    val manager = ProviderManager(client, null) { _, _ -> error("unexpected account") }

    suspend fun send(
        route: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean = false,
    ): Packet {
        val before = packets.size
        val provider = manager.getProviderByType(route)
        if (stream) provider.streamText(route, messages, params).toList()
        else provider.generateText(route, messages, params)
        assertEquals(before + 1, packets.size)
        return packets.last()
    }
}

internal fun simulatedGoogle() = ProviderSetting.Google(
    apiKey = "fixture", baseUrl = "https://relay.example/v1beta", useInteractionsApi = true,
    clientCompat = ClientCompatProfile.ANTIGRAVITY,
    antigravityTools = GoogleToolOptions(GoogleToolPolicy.NATIVE_MIXED),
)

internal class MixedRound(
    val packets: List<GoogleWire.Packet>,
    val second: StepRequest,
    val measured: List<Long>,
    val reply: UIMessage,
)

/** Real agent checkpoints provide the execution segment, question anchor, step and local result. */
internal suspend fun mixedRound(
    route: ProviderSetting.Google,
    stream: Boolean,
    signature: String = "signed",
    result: String = "verified-weather",
    model: Model = Model("demo", abilities = listOf(ModelAbility.TOOL)),
    parallel: Boolean = false,
    searchParts: List<String> = listOf(
        """{"toolCall":{"toolType":"GOOGLE_SEARCH_WEB","args":{"queries":["private-query"]},"id":"server-1"},"thoughtSignature":"call-$signature"}""",
        """{"toolResponse":{"toolType":"GOOGLE_SEARCH_WEB","response":{"text":"$result"},"id":"server-1"},"thoughtSignature":"response-$signature"}""",
    ),
): MixedRound {
    val wire = GoogleWire(searchParts + listOfNotNull(
        """{"functionCall":{"name":"save_weather","args":{"value":"sunny"},"id":"local-1"},"thoughtSignature":"local-$signature"}""",
        if (parallel) """{"functionCall":{"name":"save_weather","args":{"value":"rainy"},"id":"local-2"}}""" else null,
    ))
    val saves = mutableListOf<String>()
    val save = Tool("save_weather", "Save weather") {
        saves += it.jsonObject.getValue("value").jsonPrimitive.content
        listOf(UIMessagePart.Text("saved-once"))
    }
    val params = TextGenerationParams(model, tools = listOf(save), builtInTools = setOf(BuiltInTools.Search))
    val request = AgentRequest(
        provider = wire.manager.getProviderByType<ProviderSetting>(route), providerSetting = route,
        messages = listOf(UIMessage.user("search and save")), tools = params.tools, stream = stream, maxSteps = 2,
    )
    val steps = mutableListOf<StepRequest>()
    val measured = mutableListOf<Long>()
    val final = runAgent(request, object : AgentHooks {
        override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
            steps += StepRequest(messages, params)
            val target = route.replayTarget(params)
            val step = StepRequest(target.project(messages), params)
            measured += step.measurementPayload(target).bodyBytes(AndroidRequestFiles, exact = true)
            return step
        }
    }).last() as AgentEvent.Finished
    assertEquals(AgentFinishReason.Completed, final.reason)
    assertEquals(if (parallel) listOf("sunny", "rainy") else listOf("sunny"), saves)
    assertEquals(2, wire.packets.size)
    assertEquals(2, measured.size)
    return MixedRound(wire.packets, steps.last(), measured, final.message)
}
