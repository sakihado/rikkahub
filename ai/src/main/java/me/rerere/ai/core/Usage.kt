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
) {
    val cacheHitRate: Double? get() {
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
 * 合并同一次请求内的 usage 快照：各字段取最新的非零值。
 * 跨请求（如多轮工具调用的各个步骤）累计请用 [sum]。
 */
fun TokenUsage?.merge(other: TokenUsage): TokenUsage {
    val promptTokens = if (other.promptTokens > 0) {
        other.promptTokens
    } else {
        this?.promptTokens ?: 0
    }
    val completionTokens = if (other.completionTokens > 0) {
        other.completionTokens
    } else {
        this?.completionTokens ?: 0
    }
    val totalTokens = if (promptTokens + completionTokens == 0) other.totalTokens.takeIf { it > 0 } ?: this?.totalTokens ?: 0
        else promptTokens + completionTokens
    val cachedTokens = if (other.cachedTokens > 0) {
        other.cachedTokens
    } else {
        this?.cachedTokens ?: 0
    }
    return TokenUsage(
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        totalTokens = totalTokens,
        cachedTokens = cachedTokens,
        details = if (this?.details != null && other.details != null) {
            this.details.combine(other.details) { a, b -> b ?: a }
        } else other.details ?: this?.details,
    )
}

/**
 * 累加多次请求的 usage，每次请求都会按完整上下文计费，因此 prompt 也直接相加。
 */
fun TokenUsage?.sum(other: TokenUsage?): TokenUsage? {
    if (this == null) return other
    if (other == null) return this
    return TokenUsage(
        promptTokens = promptTokens + other.promptTokens,
        completionTokens = completionTokens + other.completionTokens,
        cachedTokens = cachedTokens + other.cachedTokens,
        totalTokens = totalTokens + other.totalTokens,
        details = if (details != null && other.details != null) details.combine(other.details) { a, b ->
            if (a == null || b == null) null else a + b
        } else null,
    )
}
