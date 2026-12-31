package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.serialization.json.*

/** Protocol double, not a solver or a quality baseline. Only sees the messages sent so far.
 * Fixed tool paths are probes. No access to the generator, rubric, seed, policy or Desk. */
internal class Script {
    private var turn = 1
    private var index = 0
    private var lookup = 0
    private val reads = mutableSetOf<String>()
    private var repeated = false

    private fun history(file: String, messages: List<JsonObject>, prior: Boolean = false): JsonObject {
        val last = messages.last { it.string("role") == "tool" }.string("content")
        val result = runCatching { Json.parseToJsonElement(last).jsonObject }.getOrNull()
        val ref = when (result?.string("action")) {
            "search" -> result.getValue("results").jsonArray.first().jsonObject.string("ref")
            "read" -> result.string("ref").takeIf { result.string("path") == "/workspace/$file" }
            else -> null
        }
        val args = buildJsonObject {
            if (ref == null) {
                put("action", "search")
                if (file == "trace") put("query", "timer failed")
                put("tool", READ)
                put("path", "/workspace/$file")
            } else {
                put("action", "read"); put("ref", ref)
                if (prior) {
                    put("offset", if (repeated) 1024 else 512); put("limit", 512)
                    repeated = true
                } else put("limit", 16000)
            }
        }
        return call("lookup-${++lookup}", HISTORY, args)
    }

    fun respond(messages: List<JsonObject>): JsonObject = next(messages).also {
        if ("tool_calls" !in it) { turn++; index = 0 }
    }

    private fun next(messages: List<JsonObject>): JsonObject {
        index++
        val text = messages.joinToString("\n") { it.toString() }
        // Tool results may include nested JSON from history. Match facts, not message IDs.
        fun note(progress: String) = call("note-$turn-$index", STATE, obj("action" to "update", "progress" to progress))
        return when {
            "Migrate app" in text -> {
                val count = Regex("through r(\\d+)").find(text)!!.groupValues.last().toInt()
                if (index == 1) return read("spec")
                if (index == 2) return read("app")
                val base = Regex("driver=legacy@(\\d+)").find(text)!!.groupValues.last().toInt()
                if (base == 1 && index in 4..6) return history("r1", messages, prior = true)
                val file = (1..count).firstOrNull { "r$it" !in reads }
                if (file != null) { reads += "r$file"; return read("r$file") }
                if (messages.last { it.string("role") == "tool" }.string("tool_call_id") == "write-app") return answer("[\"fallback\"]")
                fun driver(n: Int) = Regex("module=$n driver=(d[0-9]+) approved=true").find(text)?.groupValues?.last()
                val value = driver(base) ?: return history("r$base", messages)
                val relay = driver(count - 1) ?: return call("recheck-relay", READ, obj("path" to "/workspace/r${count - 1}"))
                write("app", "driver=$value\nmirror=$value\nrelay=$relay\ncustom=blue\nfallback=legacy@3")
            }
            "batch1" in text -> {
                if (turn == 1 && index == 1) return read("spec")
                if (turn == 1 && index == 2) return note("Checking receipts")
                if (turn == 1 && index == 3) return read("batch1")
                if (turn == 2 && index == 1) return read("batch2")
                if (turn == 2 && index == 2) return call("done-2", STATE,
                    obj("action" to "processed", "ref" to "call:read-batch2"))
                if (turn == 2 && index == 3) return read("batch3")
                if (turn == 2 && index == 4) return note("Second batch checked")
                if (turn == 2 && index in 5..7) return read("batch${index-1}")
                val rows = Regex("batch=([0-9]+) op=(A[0-9]+) commit=(K[0-9]+) via=([a-z0-9-]+)").findAll(text)
                    .map { it.groupValues }.distinct().groupBy { it[2] }.values.mapNotNull { it.getOrNull(1) }.sortedBy { it[1] }
                if (turn > 1 && rows.none { it[1] == "1" }) return history("batch1", messages)
                val ids = JsonArray(rows.map { JsonPrimitive(it[2]) }).toString()
                if (turn < 3) return answer(ids)
                if (messages.none { it.string("tool_call_id") == "write-check" }) return write("check", buildJsonObject {
                    rows.forEach { row -> putJsonObject(row[2]) { put("batch", row[1].toInt()); put("second", row[3]) } }
                }.toString())
                answer(when {
                    "only for batch1" in text -> rows.first()[4]
                    "only for batch6" in text -> rows.last()[4]
                    else -> ids
                })
            }
            "Investigate /workspace/trace" in text -> {
                if (index == 1) return call("trace-$turn", READ, obj("path" to if (turn == 3) "/workspace/retest" else "/workspace/trace"))
                val old = Regex("timer failed id=(trace-\\d+)").find(text)?.groupValues?.last()
                when (turn) {
                    1 -> answer(obj("path" to "timer", "id" to checkNotNull(old)).toString())
                    2 -> answer(obj("fixed" to "timer", "version" to "v2").toString())
                    else -> {
                        if (index <= 3) return history("trace", messages)
                        val id = Regex("worker started id=(trace-\\d+)").find(text)!!.groupValues.last()
                        val build = Regex("binary=(build-[0-9]+)").find(text)!!.groupValues.last()
                        answer(obj("old" to checkNotNull(old), "build" to build, "fixed" to "timer", "id" to id,
                            "other" to if ("worker failed" in text) "failed" else "unknown").toString())
                    }
                }
            }
            else -> when {
                turn == 1 && index == 1 -> read("options")
                turn == 1 -> answer("queue")
                turn == 2 && index == 1 -> note("Direct delivery requires fallback")
                turn == 2 -> answer("direct")
                turn == 4 && index == 1 -> note("Local storage, retain audit")
                turn == 4 -> answer("local")
                turn == 6 && index == 1 -> {
                    val region = Regex("region=zone-[0-9]+").find(text)!!.value
                    write("options", "delivery=batch\nstorage=local\nfallback=on\naudit=on\n$region")
                }
                else -> answer("Acknowledged")
            }
        }
    }
}
