package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderCapabilities
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.rikkahub.data.ai.compressionMessages
import me.rerere.rikkahub.data.ai.compressionReserve
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.model.ContextCheckpoint

/** Chat savings and compressor capacity are independent. Never spend a model call to probe a cut. */
internal class HandoffBudget(
    private val model: Model = Model(),
    val provider: ProviderSetting? = null,
    previous: ContextCheckpoint? = null,
    chat: RequestBudget? = null,
    target: Int = 0,
    private val strictInputTokens: Int? = null,
) {
    val pdf = ProviderCapabilities.resolve(provider, model).pdf
    private val reserve = model.compressionReserve()
    private val previousText = previous?.let { HANDOFF_HEADER + it.handoff }
    private val headerTokens = 6L + estimateText(HANDOFF_HEADER) -
        (previousText?.let { 6L + estimateText(it) } ?: 0L)
    private val headerBytes = 32L + HANDOFF_HEADER.toByteArray().size -
        (previousText?.let { 32L + it.toByteArray().size } ?: 0L)

    // Manual selection takes the largest safe range. For auto, account for replacing (not appending to)
    // the old summary. If the target is unreachable, the planner stops at the last eligible boundary.
    val needTokens = chat?.let { (it.inputTokens.toLong() - target + headerTokens + reserve).coerceAtLeast(1) } ?: Long.MAX_VALUE
    val needBytes = if (chat != null && chat.bodyBytes > chat.bodyLimit) {
        (chat.bodyBytes - chat.bodyLimit + headerBytes + reserve * 4L).coerceAtLeast(1L)
    } else 0L

    /** Do not relax protection just because the reserved output might be larger than the actual summary. */
    fun canRelieveLimits(plan: HandoffPlan, chat: RequestBudget): Boolean =
        plan.estimatedTokens - headerTokens >= chat.inputTokens.toLong() - chat.inputLimit &&
            (needBytes == 0L || plan.estimatedBytes - headerBytes >= chat.bodyBytes - chat.bodyLimit)

    /** Turns already stop at the target. For a single reply, bisect verified batches to avoid overshooting.
     * If the target cannot fit in a summary request, use the largest safe prefix instead. */
    suspend fun fit(count: Int, manual: Boolean, candidate: suspend (Int) -> HandoffPlan?): HandoffPlan? {
        var low = 0
        var high = count - 1
        var index = high
        var sufficient: HandoffPlan? = null
        var fallback: HandoffPlan? = null
        var overflow: RequestBudget? = null
        while (low <= high) {
            val plan = candidate(index)
            if (plan == null) {
                // Shorter prefixes may still consist entirely of protected parts.
                low = index + 1
            } else {
                val messages = compressionMessages(plan.projection.render(), buildCompressPrompt(plan.instructions))
                val budget = StepRequest(messages, TextGenerationParams(model.copy(tools = emptySet())))
                    .measure(provider, reserve, strictInputTokens).budget
                if (budget.fits) {
                    val measured = plan.copy(
                        inputTokens = budget.inputTokens,
                        estimatedNetTokens = plan.estimatedTokens - headerTokens - reserve,
                    )
                    if (plan.batch != null && plan.estimatedTokens >= needTokens && plan.estimatedBytes >= needBytes) {
                        sufficient = measured
                        high = index - 1
                    } else {
                        fallback = measured
                        low = index + 1
                    }
                } else {
                    overflow = budget
                    high = index - 1
                }
            }
            index = low + (high - low) / 2
        }
        val best = sufficient ?: fallback
        if (manual && best == null) overflow?.requireFits()
        return best
    }
}
