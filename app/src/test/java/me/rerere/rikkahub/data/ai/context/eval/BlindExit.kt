package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.context.fingerprint
import java.io.File

internal enum class Profile(val model: String, val host: String, val cap: Int) {
    LEGACY(FLASH, HOST, OUTPUT),
    DEEPSEEK(FLASH, HOST, 32768),
    ASTRA("gpt-6.3-astra", "https://aihub.dog/v1", 32768);

    val responses get() = this == ASTRA
    val url get() = host + if (responses) "/responses" else "/chat/completions"

    // Same pinned response aliases as the D0 exit. Never discover other models at run time.
    fun accepts(returned: String) = if (responses) returned == model else returned in
        setOf(FLASH, "deepseek-v4-flash", "deepseek-v4.1-flash", "deepseek-v4.1-flash-1214")

    fun allowance(receipts: File? = null) = Allowance(requests = 160, seconds = 7200, receipts = receipts,
        fixedInput = 1_000_000, perRequest = cap, input = Long.MAX_VALUE, output = Long.MAX_VALUE)

    /** Inspect the production encoding; never translate or rewrite it. */
    fun verify(body: JsonObject, names: List<String>) {
        check(body.string("model") == model && body["stream"] == JsonPrimitive(false))
        val shared = setOf("model", "tools", "stream")
        if (responses) {
            check(body.keys.all { it in shared + setOf("input", "instructions", "reasoning", "store", "include",
                "prompt_cache_key", "max_output_tokens") })
            check(body.getValue("input").jsonArray.isNotEmpty() && body["store"] == JsonPrimitive(false))
            check(body.getValue("reasoning").jsonObject.string("effort") == "xhigh")
            check(body["max_output_tokens"] == JsonPrimitive(cap))
        } else {
            check(body.keys.all { it in shared + setOf("messages", "temperature", "thinking", "max_tokens", "top_p") })
            check(body.getValue("messages").jsonArray.isNotEmpty() && body["thinking"] == obj("type" to "disabled"))
            check(body["max_tokens"] == JsonPrimitive(cap) && body.string("temperature").toDouble() == 0.0)
        }
        val expected = if (this == LEGACY) listOf(READ, WRITE, HISTORY, STATE)
            else listOf(READ, WRITE, EDIT, LIST, SEARCH, HISTORY, STATE)
        check(names == expected)
        check(body.getValue("tools").jsonArray.map { tool ->
            val entry = tool.jsonObject
            check(entry.string("type") == "function")
            (if (responses) entry else entry.getValue("function").jsonObject).string("name")
        } == expected)
    }
}

/** Report only fixed validation boundaries, never an exception, ID, argument or response. */
internal enum class ExitCheck {
    EXCHANGE, RESPONSE, MODEL, PROTOCOL, CALL_IDS, GROUP_SIZE, TOOL_ARGUMENTS, DUPLICATE_CALLS,
    REPEAT_PERIOD_1, REPEAT_PERIOD_2, REPEAT_PERIOD_3, TOOL_NAME, USAGE, RECORD,
}

/** Reject runaway tool turns before execution. IDs and surrounding text do not reset a loop. */
internal const val LOOP_HINT = "Repeated read-only group skipped. No new results. Change the query or approach, use existing evidence, or explain what is missing."

internal class LoopGuard(private val redirectReads: Boolean = false) {
    var redirect: ExitCheck? = null
        private set
    var sameGroup = false
        private set
    var notices = 0
        private set
    var emptyGroups = 0
    var followUp = false
        private set
    val hint get() = redirect?.let {
        val advice = if (followUp) " Repeated searches returned no matches. Stop this search cycle; the snapshot is partial. Use what you have or report the blocker."
            else ""
        "$LOOP_HINT [notice $notices]$advice"
    }
    private val recent = ArrayDeque<String>()
    fun checkGroup(functions: List<JsonObject>, checking: (ExitCheck) -> Unit = {}) {
        val previous = redirect
        val lastChance = previous != null && !followUp && emptyGroups >= 3
        followUp = false
        redirect = null
        sameGroup = false
        if (functions.isEmpty()) {
            recent.clear()
            return
        }
        checking(ExitCheck.GROUP_SIZE)
        check(functions.size <= 64)
        checking(ExitCheck.TOOL_ARGUMENTS)
        val keys = functions.map { fn ->
            val args = Json.parseToJsonElement(fn.string("arguments")).jsonObject
            fingerprint(fn.string("name") + JsonObject(args.toSortedMap()))
        }
        checking(ExitCheck.DUPLICATE_CALLS)
        check(keys.groupingBy { it }.eachCount().values.none { it >= 8 })
        val signature = fingerprint(keys.sorted().joinToString())
        sameGroup = signature == recent.lastOrNull()
        recent.addLast(signature)
        if (recent.size > 12) recent.removeFirst()
        for (period in 1..3) if (recent.size >= 4 * period) {
            if (recent.takeLast(4 * period).chunked(period).distinct().size != 1) continue
            val reason = when (period) {
                1 -> ExitCheck.REPEAT_PERIOD_1
                2 -> ExitCheck.REPEAT_PERIOD_2
                else -> ExitCheck.REPEAT_PERIOD_3
            }
            checking(reason)
            // Only a run of entirely empty searches gets a second chance. Neither skipped group runs.
            followUp = lastChance && functions.all { it.string("name") == SEARCH }
            check(redirectReads && (previous == null || followUp) && notices < 4 &&
                functions.all { it.string("name") in setOf(READ, LIST, SEARCH) })
            redirect = reason
            notices++
            return
        }
    }
}

/** Protocol fixtures only, fed into ResponseAPI.generateText just as a captured HTTP response would be. */
internal fun responsesFixture(message: JsonObject, number: Int, input: Int, output: Int, hit: Int) = buildJsonObject {
    put("id", "resp_$number"); put("object", "response"); put("status", "completed"); put("model", Profile.ASTRA.model)
    putJsonArray("output") {
        addJsonObject {
            put("type", "reasoning"); put("id", "rs_$number"); put("encrypted_content", "opaque_$number"); putJsonArray("summary") {}
        }
        for (entry in message["tool_calls"]?.jsonArray.orEmpty()) addJsonObject {
            val fn = entry.jsonObject.getValue("function").jsonObject
            put("type", "function_call"); put("status", "completed"); put("call_id", entry.jsonObject.string("id"))
            put("name", fn.string("name")); put("arguments", fn.string("arguments"))
        }
        if ("tool_calls" !in message) addJsonObject {
            put("type", "message"); put("role", "assistant"); put("status", "completed")
            putJsonArray("content") { add(obj("type" to "output_text", "text" to message.string("content"))) }
        }
    }
    putJsonObject("usage") {
        put("input_tokens", input); put("output_tokens", output); put("total_tokens", input + output)
        putJsonObject("input_tokens_details") { put("cached_tokens", hit) }
        putJsonObject("output_tokens_details") { put("reasoning_tokens", 17) }
    }
}
