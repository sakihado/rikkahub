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
        return if (input > 0 && details.consistentInput()) read.toDouble() / input else null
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
    // Keep malformed counters apart from absent counters without storing arbitrary wire
    // values or changing valid bills. A later snapshot can correct each field separately.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val inputIssues: Set<InputIssue> = emptySet(),
) {
    enum class InputIssue { TOTAL, UNCACHED, READ, WRITE, PARTITION }

    /** Only reported counters constrain an input. A read and its uncached remainder
     * partition the input (plus creation, where reported). A read or a write alone
     * is a lower bound, never evidence that the other classes cost zero. */
    fun consistentInput(legacyRead: Int? = null): Boolean {
        if (inputIssues.isNotEmpty()) return false
        val total = input ?: return false
        val read = cacheRead ?: legacyRead
        if (total < 0 || (read ?: 0) < 0 || (cacheWrite ?: 0) < 0 || (uncached ?: 0) < 0) return false
        val sum = (read ?: 0).toLong() + (cacheWrite ?: 0) + (uncached ?: 0)
        return if (read != null && uncached != null) sum == total.toLong() else sum <= total
    }

    /** Same HTTP attempt. Only a new value for the affected field repairs it. */
    fun updatedBy(next: TokenDetails): TokenDetails {
        val issues = next.inputIssues.toMutableSet()
        fun update(field: InputIssue, old: Int?, value: Int?): Int? {
            // Preserve a representable alias for display even if the field isn't trusted.
            if (value != null || field in next.inputIssues) return value
            if (field in inputIssues) issues.add(field)
            return old
        }
        return TokenDetails(
            update(InputIssue.TOTAL, input, next.input), update(InputIssue.UNCACHED, uncached, next.uncached),
            update(InputIssue.READ, cacheRead, next.cacheRead), update(InputIssue.WRITE, cacheWrite, next.cacheWrite),
            next.output ?: output, next.thinking ?: thinking, issues,
        )
    }

    /** Different requests: opposite partition errors must not cancel in a turn/branch. */
    internal fun sum(other: TokenDetails): TokenDetails {
        fun add(a: Int?, b: Int?) = if (a == null || b == null) null else a + b
        fun TokenDetails.contradictsInput() = inputIssues.isNotEmpty() || (input != null && !consistentInput())
        return TokenDetails(
            add(input, other.input), add(uncached, other.uncached), add(cacheRead, other.cacheRead),
            add(cacheWrite, other.cacheWrite), add(output, other.output), add(thinking, other.thinking),
            if (contradictsInput() || other.contradictsInput()) setOf(InputIssue.PARTITION) else emptySet(),
        )
    }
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
        details = if (left != null && right != null) left.sum(right) else null,
    )
}
