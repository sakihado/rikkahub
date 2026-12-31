package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.serialization.json.*
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.data.ai.context.RequestBudget
import me.rerere.rikkahub.data.ai.tools.sessionActions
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
    val hit: Int, val output: Int, val operation: String, val round: Int, val bytes: Int,
    val input: Int = budget.localTokens, val calls: List<String> = emptyList()) {
    var returnedModel = FLASH
    var repeatPath = 0
    var repeatPage = 0
    var reasoning: Int? = null
    var results = emptyList<String>()
    var exchangeMs = 0L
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

/** Never proceed with app headers. Only the supervised workers can reach the fixed loopback exit. */
internal class TrialExit(val funds: Allowance, private val exchange: ((String) -> String)? = null,
    val profile: Profile = Profile.LEGACY) {
    private val loops = LoopGuard(redirectReads = profile != Profile.LEGACY)
    val redirect get() = loops.redirect
    val sameGroup get() = loops.sameGroup
    val hint get() = loops.hint
    val issuedHint get() = hint?.let { loops.notices }
    var checkedHint: Int? = null
        private set
    private var previousEmpty = 0
    var hintOnWire = false
        private set
    var failedCheck: ExitCheck? = null
        private set
    enum class Fault { NONE, DISCONNECT, MISSING, REJECT }
    val steps = mutableListOf<Sent>()
    var received = 0
        private set
    private val handles = Handles()
    var round = 0
    var fault = Fault.NONE
    lateinit var reply: (List<JsonObject>) -> JsonObject
    lateinit var decision: Decision
        private set
    private lateinit var budget: RequestBudget
    private lateinit var names: List<String>
    fun prepare(chosen: Decision, measured: RequestBudget, tools: List<String>, emptySearches: Int) {
        val last = steps.lastOrNull()
        if (redirect == null) {
            val allEmpty = last != null && last.round == round && last.calls.isNotEmpty() &&
                last.operation.split('+').all { it == "find" } && last.calls.size == emptySearches - previousEmpty
            loops.emptyGroups = if (allEmpty) loops.emptyGroups + 1 else 0
        }
        previousEmpty = emptySearches
        checkedHint = null
        hintOnWire = false
        decision = chosen
        budget = measured
        names = tools
    }
    private val client = OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false)
        .dns { error("No DNS") }.addInterceptor { chain ->
            received++
            val request = chain.request()
            check(request.url.toString() == profile.url && request.method == "POST")
            val wire = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val bytes = wire.toByteArray().size
            check(FAKE !in wire && bytes <= 8 * 1024 * 1024)
            val body = Json.parseToJsonElement(wire).jsonObject
            profile.verify(body, names)
            funds.reserve(bytes, budget.localTokens, profile.cap)
            checkedHint = issuedHint
            hintOnWire = hint?.let { it in wire } == true
            if (fault == Fault.DISCONNECT) throw java.io.IOException("disconnected")
            if (fault == Fault.REJECT) return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(400).message("fixture").body("""{"error":{"code":"context_length_exceeded","message":"too large"}}"""
                    .toResponseBody("application/json".toMediaType())).build()
            var checking = ExitCheck.EXCHANGE
            val raw = try {
                val start = System.nanoTime()
                val raw = exchange?.invoke(wire) ?: fixture(body).toString()
                val elapsed = (System.nanoTime() - start) / 1_000_000
                checking = ExitCheck.RESPONSE
                check(raw.toByteArray().size <= 4 * 1024 * 1024)
                val response = Json.parseToJsonElement(raw).jsonObject
                val returned = response.string("model")
                if (profile != Profile.LEGACY) {
                    check(response["error"] == null || response["error"] == JsonNull)
                    checking = ExitCheck.MODEL
                    check(profile.accepts(returned) && (steps.firstOrNull()?.returnedModel ?: returned) == returned)
                }
                checking = ExitCheck.PROTOCOL
                val message: JsonElement
                val ids: List<String>
                val functions: List<JsonObject>
                if (profile.responses) {
                    check(response.string("status") == "completed")
                    message = response.getValue("output").jsonArray
                    val items = message.map { it.jsonObject }
                    check(items.all { it.string("type") in setOf("message", "function_call", "reasoning") &&
                        it.string("status") in setOf("", "completed") })
                    functions = items.filter { it.string("type") == "function_call" }
                    ids = functions.map { it.string("call_id") }
                    val replies = items.filter { it.string("type") == "message" }
                    check(replies.all { item -> item.string("role") == "assistant" &&
                        item.getValue("content").jsonArray.all { it.jsonObject.string("type") == "output_text" } })
                    check(functions.isNotEmpty() || replies.any { it.getValue("content").jsonArray.isNotEmpty() })
                } else {
                    val choice = response.getValue("choices").jsonArray.single().jsonObject
                    message = choice.getValue("message").jsonObject
                    check(message.string("role") == "assistant")
                    if (profile != Profile.LEGACY) check(message.string("refusal").isEmpty())
                    val calls = message["tool_calls"]?.takeUnless { it == JsonNull }?.jsonArray.orEmpty().map { it.jsonObject }
                    check(choice.string("finish_reason") == if (calls.isEmpty()) "stop" else "tool_calls")
                    ids = calls.map { it.string("id") }
                    functions = calls.map { it.getValue("function").jsonObject }
                }
                // Classify model-local stops only after validating the complete usage envelope.
                checking = ExitCheck.USAGE
                val usage = response.getValue("usage").jsonObject
                fun count(key: String) = usage.getValue(key).jsonPrimitive.int
                val input = count(if (profile.responses) "input_tokens" else "prompt_tokens")
                val outputKey = if (profile.responses) "output_tokens" else "completion_tokens"
                val output = count(outputKey)
                val reasoning = usage["${outputKey}_details"]?.takeUnless { it == JsonNull }?.jsonObject
                    ?.get("reasoning_tokens")?.jsonPrimitive?.int
                val hit = if (profile.responses) usage.getValue("input_tokens_details").jsonObject
                    .getValue("cached_tokens").jsonPrimitive.int else count("prompt_cache_hit_tokens")
                check(input in 1..funds.pending && output in 1..profile.cap && count("total_tokens") == input + output)
                check(hit in 0..input && (profile.responses || count("prompt_cache_miss_tokens") == input - hit))
                check(reasoning == null && !profile.responses || reasoning != null && reasoning in 0..output)
                checking = ExitCheck.CALL_IDS
                check(ids.none { it.isBlank() } && ids.distinct().size == ids.size)
                if (profile != Profile.LEGACY) loops.checkGroup(functions) { checking = it }
                checking = ExitCheck.TOOL_NAME
                val operations = functions.map { fn ->
                    check(fn.string("name") in names)
                    when (fn.string("name")) {
                        EDIT -> "edit"
                        LIST -> "list"
                        SEARCH -> "find"
                        READ -> "file"
                        WRITE -> "write"
                        HISTORY, STATE -> Json.parseToJsonElement(fn.string("arguments")).jsonObject.string("action")
                            .takeIf { it in sessionActions || it in listOf("read", "search", "handoff") } ?: "other"
                        else -> error("outside tool set")
                    }
                }
                checking = ExitCheck.RECORD
                steps += Sent(decision, budget, handles.digest(wire), handles.digest(message.toString()), hit, output,
                    operations.joinToString("+").ifEmpty { "answer" }, round, bytes, input, ids).also {
                    it.returnedModel = returned
                    it.reasoning = reasoning
                    it.exchangeMs = elapsed
                }
                raw
            } catch (_: Exception) {
                failedCheck = checking
                throw java.io.IOException("trial exchange failed")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(raw.toResponseBody("application/json".toMediaType())).build()
        }.build()
    val manager = ProviderManager(client, null) { _, _ -> error("No accounts") }

    private fun fixture(body: JsonObject): JsonObject {
        val message = try {
            reply(body.getValue(if (profile.responses) "input" else "messages").jsonArray.map { it.jsonObject })
        } catch (_: Exception) {
            throw java.io.IOException("invalid fixture response at step $received")
        }
        val input = budget.localTokens
        val hit = minOf(input, budget.comparison?.selected?.reuse?.common ?: 0) * 4 / 5
        val output = message.toString().toByteArray().size / 3 + 1
        check(output <= profile.cap)
        if (profile.responses) return responsesFixture(message, received, input, output + 17, hit)
        return buildJsonObject {
            put("id", "response-$received"); put("model", FLASH); put("object", "chat.completion"); put("created", 1)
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
    }
}
