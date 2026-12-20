package me.rerere.ai.util

/** Approximate input size when provider usage for the next request is not yet available. */
const val BYTES_PER_TOKEN_ESTIMATE = 4L

/**
 * 长任务中途自动裁剪工具输出的配置，对应聊天页工具栏图标的三个滑块。
 *
 * 三个值都是 0 表示关闭；任一为 0（滑块在最左端）同样视为关闭，不会触发自动裁剪。
 */
data class AutoTrimConfig(
    /** 保留最近多少个 Agent step 组的完整输出；同一步的多个工具结果算一组 */
    val keepRecentSteps: Int,
    /** 本次至少能释放多少字节才动手，避免为一点点体积破坏提示词缓存 */
    val minFreeBytes: Long,
    /** 上下文占用达到多少 token 后才开始考虑裁剪 */
    val contextTokens: Int,
) {
    val isEnabled: Boolean
        get() = keepRecentSteps > 0 && minFreeBytes > 0 && contextTokens > 0

    companion object {
        /** 全部关闭 */
        val Disabled = AutoTrimConfig(keepRecentSteps = 0, minFreeBytes = 0L, contextTokens = 0)
    }
}

/** 一次自动裁剪要处理哪些步骤 */
data class AutoTrimPlan(
    val targets: List<TrimmableStepSize>,
    /** 这批步骤裁剪后可以释放的净体积 */
    val freedBytes: Long,
)

/**
 * 一次自动裁剪的分组键。
 *
 * 同一个 Agent step 可能同时产生多个工具结果，不能把它们当成多个独立 step 计算。
 * 旧消息没有 stepIndex 时退回到 partIndex，保证旧会话仍然可以稳定处理。
 */
private data class AutoTrimGroupKey(
    val messageId: kotlin.uuid.Uuid,
    val stepIndex: Int?,
    val fallbackPartIndex: Int,
)

/**
 * 判断这一步工具执行完之后是否该做一次批量自动裁剪。
 *
 * 保留最近 [AutoTrimConfig.keepRecentSteps] 个 Agent step 组不动，更早的完整组一次性标记。
 * 批量而非每次滑一格，是为了让裁剪后的请求前缀保持稳定。
 */
fun HistoryTrimStats.planAutoTrim(
    config: AutoTrimConfig,
    contextTokens: Int?,
): AutoTrimPlan? {
    if (!config.isEnabled) return null
    if (contextTokens == null || contextTokens < config.contextTokens) return null

    val untrimmed = steps.filter { !it.trimmed }
    if (untrimmed.isEmpty()) return null

    val groups = untrimmed
        .groupBy { step ->
            AutoTrimGroupKey(
                messageId = step.messageId,
                stepIndex = step.stepIndex,
                fallbackPartIndex = if (step.stepIndex == null) step.partIndex else 0,
            )
        }
        .values
        .sortedWith(
            compareBy<List<TrimmableStepSize>> { group -> group.minOf { it.messageIndex } }
                .thenBy { group -> group.minOf { it.partIndex } }
        )

    if (groups.size <= config.keepRecentSteps) return null

    val targets = groups
        .dropLast(config.keepRecentSteps)
        .flatten()
    val freed = targets.sumOf { it.savedBytes }
    if (freed < config.minFreeBytes) return null
    return AutoTrimPlan(targets = targets, freedBytes = freed)
}
