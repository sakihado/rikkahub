package me.rerere.ai.core

import kotlinx.serialization.Serializable

@Serializable
data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val totalTokens: Int = 0,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val details: TokenDetails? = null,
    // Totals remain the sum of known requests, never a claim that missing requests cost zero.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val partial: Boolean = false,
) {
    /** Only for a single request, never for a turn total. A cache subtotal is not the input. */
    val reportedInput: Int? get() = (if (details == null) promptTokens else details.input)
        ?.takeIf { !partial && it > 0 }

    val completeRequest: Boolean get() = !partial && promptTokens > 0 &&
        (completionTokens > 0 || details?.output == 0) && (details == null || details.input != null && details.output != null)

    val cacheHitRate: Double? get() {
        if (partial) return null
        val read = details?.cacheRead ?: return null
        val input = details.input ?: return null
        return if (input > 0 && read in 0..input) read.toDouble() / input else null
    }
}

/** Nullable fields distinguish missing reports from measured zero. Output excludes known reasoning. */
@Serializable
data class TokenDetails(
    val input: Int? = null,
    val uncached: Int? = null,
    val cacheRead: Int? = null,
    val cacheWrite: Int? = null,
    val output: Int? = null,
    val thinking: Int? = null,
) {
    fun combine(other: TokenDetails, op: (Int?, Int?) -> Int?) = TokenDetails(
        op(input, other.input), op(uncached, other.uncached), op(cacheRead, other.cacheRead),
        op(cacheWrite, other.cacheWrite), op(output, other.output), op(thinking, other.thinking),
    )
}

/**
 * 累加多次请求的 usage，每次请求都会按完整上下文计费，因此 prompt 也直接相加。
 */
fun TokenUsage?.sum(other: TokenUsage?): TokenUsage? {
    if (this == null) return other
    if (other == null) return this
    val left = details
    val right = other.details
    return TokenUsage(
        promptTokens = promptTokens + other.promptTokens,
        completionTokens = completionTokens + other.completionTokens,
        cachedTokens = cachedTokens + other.cachedTokens,
        totalTokens = totalTokens + other.totalTokens,
        partial = partial || other.partial,
        details = if (left != null && right != null) left.combine(right) { a, b ->
            if (a == null || b == null) null else a + b
        } else null,
    )
}
