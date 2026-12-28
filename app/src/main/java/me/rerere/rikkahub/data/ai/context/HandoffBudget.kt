package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.rikkahub.data.ai.compressionMessages
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt

/** Chat savings and compressor capacity are independent. Never spend a model call to probe a cut. */
internal class HandoffBudget(
    private val model: Model = Model(),
    private val provider: ProviderSetting? = null,
    private val chat: RequestBudget? = null,
    target: Int = 0,
    private val strictInputTokens: Int? = null,
    private val params: TextGenerationParams = TextGenerationParams(model, customHeaders = model.customHeaders),
    val meter: RequestMeter = RequestMeter.PROVIDERLESS,
) {
    init {
        require(provider == null || meter !== RequestMeter.PROVIDERLESS) {
            "HandoffBudget requires a host-assembled RequestMeter when provider is set"
        }
    }

    val replay = meter.replayTarget(provider, params)
    val reserve = model.compressionReserve()
    // A new stage adds a directory entry. Never credit the previous summary: it may stay relevant.
    private val headerTokens = 6L + estimateText(HANDOFF_HEADER + STAGE_LOOKUP)
    private val headerBytes = 32L + (HANDOFF_HEADER + STAGE_LOOKUP).toByteArray().size

    val needTokens = chat?.let { (it.inputTokens.toLong() - target + headerTokens + reserve).coerceAtLeast(1) } ?: Long.MAX_VALUE
    val needBytes = if (chat != null && chat.bodyBytes > chat.bodyLimit) {
        (chat.bodyBytes - chat.bodyLimit + headerBytes + reserve * 4L).coerceAtLeast(1L)
    } else 0L

    /** Do not relax protection just because the reserved output might be larger than the actual summary. */
    fun canRelieveLimits(plan: HandoffPlan, chat: RequestBudget): Boolean =
        canRelieveLimits(plan.estimatedTokens.toLong(), plan.estimatedBytes, chat)

    private fun canRelieveLimits(tokens: Long, bytes: Long, budget: RequestBudget) =
        tokens - headerTokens >= budget.inputTokens.toLong() - budget.inputLimit &&
            (needBytes == 0L || bytes - headerBytes >= budget.bodyBytes - budget.bodyLimit)

    /** Do not keep proposing the same small phase that the automatic planner must reject. */
    fun viablePhase(tokens: Long, bytes: Long): Boolean = when {
        chat == null -> true
        !chat.fits -> canRelieveLimits(tokens, bytes, chat)
        else -> tokens > headerTokens + reserve
    }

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
                // Whole-turn candidates are non-null. A batch prefix with a protected hole
                // cannot be extended, but a shorter prefix before the hole may still be complete.
                high = index - 1
            } else {
                val messages = compressionMessages(plan.projection.render(), buildCompressPrompt(plan.instructions))
                val budget = meter.prepareCompressionStep(messages, params, provider, strictInputTokens).budget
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
