package me.rerere.ai.provider.providers

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.core.TokenDetails
import me.rerere.ai.core.TokenDetails.InputIssue
import me.rerere.ai.core.TokenUsage
import java.math.BigDecimal

// Do not round through Double or let exponent notation silently truncate a fraction.
private fun JsonElement.exactCount(): Int? {
    val text = (this as? JsonPrimitive)?.content ?: return null
    val value = text.toIntOrNull() ?: try {
        BigDecimal(text).intValueExact()
    } catch (_: NumberFormatException) {
        return null
    } catch (_: ArithmeticException) {
        return null
    }
    return value.takeIf { it >= 0 }
}

private fun JsonObject.count(name: String) = (get(name) as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }

/** Decode only input evidence here. An invalid split must not erase valid billed totals. */
private class InputCounts {
    val issues = mutableSetOf<InputIssue>()

    fun read(field: InputIssue, value: JsonElement?): Int? {
        if (value == null) return null
        return value.exactCount().also { if (it == null) issues.add(field) }
    }
}

private fun Int?.without(subset: Int?) = if (this == null || subset == null || subset > this) null else this - subset

internal fun JsonObject.openAiUsage(responses: Boolean): TokenUsage {
    val inputKey = if (responses) "input_tokens" else "prompt_tokens"
    val outputKey = if (responses) "output_tokens" else "completion_tokens"
    val counts = InputCounts()
    val input = counts.read(InputIssue.TOTAL, get(inputKey))
    val output = count(outputKey)
    // Preserve dialect precedence for the bill, but validate every reported alias.
    // A valid fallback cannot turn another explicitly invalid counter into an omission.
    val nested = counts.read(InputIssue.READ, (get("${inputKey}_details") as? JsonObject)?.get("cached_tokens"))
    val cached = counts.read(InputIssue.READ, get("cached_tokens"))
    val hit = counts.read(InputIssue.READ, get("prompt_cache_hit_tokens"))
    val read = nested ?: cached ?: hit
    val miss = counts.read(InputIssue.UNCACHED, get("prompt_cache_miss_tokens"))
    val thinking = (get("${outputKey}_details") as? JsonObject)?.count("reasoning_tokens")
    return TokenUsage(input ?: 0, output ?: 0, read ?: 0, count("total_tokens") ?: ((input ?: 0) + (output ?: 0)),
        // A computed remainder is not a reported miss. In particular, it must not
        // survive a partial cache update as if it were a second independent counter.
        TokenDetails(input, miss, read, output = if (thinking == null) output else output.without(thinking),
            thinking = thinking, inputIssues = counts.issues))
}

internal fun JsonObject.googleUsage(interactions: Boolean): TokenUsage {
    val counts = InputCounts()
    val input = counts.read(InputIssue.TOTAL, get(if (interactions) "total_input_tokens" else "promptTokenCount"))
    val output = count(if (interactions) "total_output_tokens" else "candidatesTokenCount")
    val thinking = count(if (interactions) "total_thought_tokens" else "thoughtsTokenCount")
    val read = counts.read(InputIssue.READ, get(if (interactions) "total_cached_tokens" else "cachedContentTokenCount"))
    val total = count(if (interactions) "total_tokens" else "totalTokenCount")
    val completion = (output ?: 0) + (thinking ?: 0)
    return TokenUsage(input ?: 0, completion, read ?: 0, total ?: ((input ?: 0) + completion),
        TokenDetails(input, cacheRead = read, output = output, thinking = thinking, inputIssues = counts.issues))
}

internal fun JsonObject.claudeUsage(): TokenUsage {
    val counts = InputCounts()
    val raw = counts.read(InputIssue.UNCACHED, get("input_tokens"))
    val read = counts.read(InputIssue.READ, get("cache_read_input_tokens"))
    val write = counts.read(InputIssue.WRITE, get("cache_creation_input_tokens"))
    val output = count("output_tokens")
    // Claude's input is derived. An invalid update must also invalidate a prior denominator.
    val sum = (raw ?: 0).toLong() + (read ?: 0) + (write ?: 0)
    if (sum > Int.MAX_VALUE || counts.issues.isNotEmpty()) counts.issues.add(InputIssue.TOTAL)
    val input = sum.takeIf { it <= Int.MAX_VALUE }?.toInt() ?: 0
    val total = input.takeIf { raw != null && write != null && read != null && counts.issues.isEmpty() }
    return TokenUsage(input, output ?: 0, read ?: 0, input + (output ?: 0),
        TokenDetails(total, raw, read, write, output, inputIssues = counts.issues))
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
