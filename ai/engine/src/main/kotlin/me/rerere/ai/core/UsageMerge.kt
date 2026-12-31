package me.rerere.ai.core

/**
 * 合并同一次请求内的 usage 快照：明细取最新显式值（含零和非法字段），旧式总量沿用非零回退。
 * 跨请求（如多轮工具调用的各个步骤）累计请用 [sum]。
 */
fun TokenUsage?.merge(other: TokenUsage): TokenUsage {
    val input = other.promptTokens.takeIf { it > 0 } ?: this?.promptTokens ?: 0
    val completion = other.completionTokens.takeIf { it > 0 } ?: this?.completionTokens ?: 0
    val previous = this?.details
    val latest = other.details
    val merged = if (previous != null && latest != null) {
        previous.updatedBy(latest)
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
