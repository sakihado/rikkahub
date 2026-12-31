package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.serialization.json.*
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.data.ai.context.RequestBudget
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

internal const val FLASH = "deepseek-flash"
internal const val HOST = "https://api.deepseek.com"
internal const val FAKE = "fixture-key-never-export"
internal const val OUTPUT = 1024
internal const val READ = "workspace_read_file"
internal const val WRITE = "workspace_write_file"
internal const val HISTORY = "conversation_history"
internal const val STATE = "session_state"
internal fun JsonObject.string(key: String) = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
internal fun obj(vararg fields: Pair<String, String>) = buildJsonObject { fields.forEach { put(it.first, it.second) } }
internal fun answer(text: String) = obj("role" to "assistant", "content" to text)
internal fun call(id: String, name: String, args: JsonObject) = buildJsonObject {
    put("role", "assistant")
    put("content", JsonNull)
    putJsonArray("tool_calls") {
        addJsonObject {
            put("id", id); put("type", "function")
            put("function", obj("name" to name, "arguments" to args.toString()))
        }
    }
}
internal fun read(file: String) = call("read-$file", READ, obj("path" to "/workspace/$file"))
internal fun write(file: String, text: String) = call("write-$file", WRITE,
    obj("path" to "/workspace/$file", "text" to text))

internal class Sent(val decision: Decision, val budget: RequestBudget, val wire: String, val action: String,
    val hit: Int, val output: Int, val operation: String, val round: Int, val bytes: Int) {
    var parsed = 0
    var coverage = 0
    var rolling: Int? = null
    var consecutive: Int? = null
    var ms = 0L
    var projections = 0
    var recalled = 0
    var marked = 0
    var notes = 0
}

/** This interceptor terminates the request. No proceed(), sockets, credentials or provider lookup by environment. */
internal class MockExit(val funds: Allowance) {
    enum class Fault { NONE, DISCONNECT, MISSING, REJECT }
    val steps = mutableListOf<Sent>()
    var received = 0
        private set
    private val handles = Handles()
    var round = 0
    var fault = Fault.NONE
    lateinit var reply: (List<JsonObject>) -> JsonObject
    private lateinit var decision: Decision
    private lateinit var budget: RequestBudget
    private lateinit var names: List<String>
    fun prepare(chosen: Decision, measured: RequestBudget, tools: List<String>) {
        decision = chosen
        budget = measured
        names = tools
    }
    private val client = OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false)
        .dns { error("No DNS") }.addInterceptor { chain ->
            received++
            val request = chain.request()
            check(request.url.toString() == "$HOST/chat/completions" && request.method == "POST")
            val wire = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val body = Json.parseToJsonElement(wire).jsonObject
            check(FAKE !in wire && body.string("model") == FLASH && body.string("stream") == "false")
            check(body.getValue("thinking").jsonObject.string("type") == "disabled")
            check(body.string("max_tokens").toInt() == OUTPUT)
            check(body.string("temperature").toDouble() == 0.0)
            check(body.getValue("tools").jsonArray.map { it.jsonObject.getValue("function").jsonObject.string("name") } == names)
            check(names == listOf(READ, WRITE, HISTORY, STATE))
            funds.reserve(wire.toByteArray().size, budget.localTokens, body.string("max_tokens").toInt())
            if (fault == Fault.DISCONNECT) throw java.io.IOException("disconnected")
            if (fault == Fault.REJECT) return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(400).message("fixture").body("""{"error":{"code":"context_length_exceeded","message":"too large"}}"""
                    .toResponseBody("application/json".toMediaType())).build()
            val message = try {
                reply(body.getValue("messages").jsonArray.map { it.jsonObject })
            } catch (_: Exception) {
                throw java.io.IOException("invalid fixture response")
            }
            val input = budget.localTokens
            val hit = minOf(input, budget.comparison?.selected?.reuse?.common ?: 0) * 4 / 5
            val output = message.toString().toByteArray().size / 3 + 1
            check(output <= OUTPUT)
            val op = message["tool_calls"]?.jsonArray?.single()?.jsonObject?.getValue("function")?.jsonObject
            val name = op?.string("name")
            val operation = when (name) {
                HISTORY, STATE -> Json.parseToJsonElement(op.string("arguments")).jsonObject.string("action")
                READ -> "file"
                WRITE -> "write"
                else -> "answer"
            }
            check(operation in listOf("file", "write", "answer", "read", "search", "processed", "update"))
            steps += Sent(decision, budget, handles.digest(wire), handles.digest(message.toString()), hit, output,
                operation, round, wire.toByteArray().size)
            val json = buildJsonObject {
                put("id", "response-${steps.size}"); put("model", FLASH); put("object", "chat.completion"); put("created", 1)
                putJsonArray("choices") {
                    addJsonObject {
                        put("index", 0); put("message", message)
                        put("finish_reason", if ("tool_calls" in message) "tool_calls" else "stop")
                    }
                }
                if (fault != Fault.MISSING) putJsonObject("usage") {
                    put("prompt_tokens", input); put("completion_tokens", output); put("total_tokens", input + output)
                    put("prompt_cache_hit_tokens", hit); put("prompt_cache_miss_tokens", input - hit)
                }
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(json.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
    val manager = ProviderManager(client, null) { _, _ -> error("No accounts") }
}
