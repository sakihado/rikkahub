package me.rerere.ai.core

/**
 * 合并同一次请求内的 usage 快照：各字段取最新的非零值。
 * 跨请求（如多轮工具调用的各个步骤）累计请用 [sum]。
 */
fun TokenUsage?.merge(other: TokenUsage): TokenUsage {
    val input = other.promptTokens.takeIf { it > 0 } ?: this?.promptTokens ?: 0
    val completion = other.completionTokens.takeIf { it > 0 } ?: this?.completionTokens ?: 0
    val previous = this?.details
    val latest = other.details
    val merged = if (previous != null && latest != null) {
        previous.combine(latest) { a, b -> b ?: a }
    } else latest ?: previous
    // Streaming totals historically mean prompt + completion. Some multimodal endpoints
    // report incompatible totals; use the standalone total only without a breakdown.
    val total = if (input + completion > 0) input + completion
        else other.totalTokens.takeIf { it > 0 } ?: this?.totalTokens ?: 0
    return TokenUsage(
        promptTokens = input,
        completionTokens = completion,
        totalTokens = total,
        cachedTokens = merged?.cacheRead ?: other.cachedTokens.takeIf { it > 0 } ?: this?.cachedTokens ?: 0,
        details = merged,
        partial = this?.partial == true || other.partial,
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
