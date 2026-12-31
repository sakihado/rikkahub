package me.rerere.ai.provider.providers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.core.TokenDetails
import me.rerere.ai.core.TokenUsage

private fun JsonObject.count(name: String) = (get(name) as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
private fun Int?.without(subset: Int?) = if (this == null || subset == null || subset > this) null else this - subset

internal fun JsonObject.openAiUsage(responses: Boolean): TokenUsage {
    val inputKey = if (responses) "input_tokens" else "prompt_tokens"
    val outputKey = if (responses) "output_tokens" else "completion_tokens"
    val input = count(inputKey)
    val output = count(outputKey)
    val read = (get("${inputKey}_details") as? JsonObject)?.count("cached_tokens")
        ?: count("cached_tokens") ?: count("prompt_cache_hit_tokens")
    val thinking = (get("${outputKey}_details") as? JsonObject)?.count("reasoning_tokens")
    return TokenUsage(input ?: 0, output ?: 0, read ?: 0, count("total_tokens") ?: ((input ?: 0) + (output ?: 0)),
        // A computed remainder is not a reported miss. In particular, it must not
        // survive a partial cache update as if it were a second independent counter.
        TokenDetails(input, count("prompt_cache_miss_tokens"), read,
            output = if (thinking == null) output else output.without(thinking), thinking = thinking))
}

internal fun JsonObject.googleUsage(interactions: Boolean): TokenUsage {
    val input = count(if (interactions) "total_input_tokens" else "promptTokenCount")
    val output = count(if (interactions) "total_output_tokens" else "candidatesTokenCount")
    val thinking = count(if (interactions) "total_thought_tokens" else "thoughtsTokenCount")
    val read = count(if (interactions) "total_cached_tokens" else "cachedContentTokenCount")
    val total = count(if (interactions) "total_tokens" else "totalTokenCount")
    val completion = (output ?: 0) + (thinking ?: 0)
    return TokenUsage(input ?: 0, completion, read ?: 0, total ?: ((input ?: 0) + completion),
        TokenDetails(input, cacheRead = read, output = output, thinking = thinking))
}

internal fun JsonObject.claudeUsage(): TokenUsage {
    val raw = count("input_tokens")
    val read = count("cache_read_input_tokens")
    val write = count("cache_creation_input_tokens")
    val output = count("output_tokens")
    val input = (raw ?: 0) + (read ?: 0) + (write ?: 0)
    return TokenUsage(input, output ?: 0, read ?: 0, input + (output ?: 0),
        TokenDetails(input.takeIf { raw != null && write != null && read != null }, raw, read, write, output))
}

/** A decoder belongs to one HTTP attempt. Merge raw fields before deriving totals: e.g. Claude
 * may send cache writes after input, and Gemini can report thinking separately from candidates. */
internal class UsageSnapshots {
    private var fields = JsonObject(emptyMap())

    fun accept(update: JsonObject): JsonObject {
        fields = JsonObject(fields + update.mapValues { (key, value) ->
            val old = fields[key]
            if (old is JsonObject && value is JsonObject) JsonObject(old + value) else value
        })
        return fields
    }
}
