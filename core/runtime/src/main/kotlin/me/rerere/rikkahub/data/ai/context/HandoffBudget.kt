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
    private val target: Int = 0,
    private val strictInputTokens: Int? = null,
    private val params: TextGenerationParams = TextGenerationParams(model, customHeaders = model.customHeaders),
    val meter: RequestMeter = RequestMeter.PROVIDERLESS,
    private val policy: ResourcePolicy = WorkloadPolicy,
    private val directed: Boolean = false,
) {
    init {
        require(provider == null || meter !== RequestMeter.PROVIDERLESS) {
            "HandoffBudget requires a host-assembled RequestMeter when provider is set"
        }
    }

    val replay = meter.replayTarget(provider, params)
    private val reserve = model.compressionReserve()
    private val cap = params.summaryCap(provider) ?: reserve

    // A soft writing goal, not the dispatch ceiling. Leave slack for reasoning and framing.
    private fun expected(tokens: Long): Int = minOf(12000L, maxOf(384L, tokens * 24 / 100), cap * 3L / 4).toInt()
    // A new stage adds a directory entry. Never credit the previous summary: it may stay relevant.
    private val headerTokens = 6L + estimateText(HANDOFF_HEADER + STAGE_LOOKUP)
    private val headerBytes = 32L + (HANDOFF_HEADER + STAGE_LOOKUP).toByteArray().size

    val needBytes = if (chat != null && chat.bodyBytes > chat.bodyLimit) chat.bodyBytes - chat.bodyLimit else 0L

    fun sufficient(tokens: Long, bytes: Long): Boolean {
        val base = chat ?: return false
        val output = expected(tokens)
        return tokens - headerTokens - output >= maxOf(1L, base.inputTokens.toLong() - target) &&
            (needBytes == 0L || bytes - headerBytes - output * 4L >= needBytes)
    }

    /** Do not relax protection just because the reserved output might be larger than the actual summary. */
    fun canRelieveLimits(plan: HandoffPlan, chat: RequestBudget): Boolean =
        canRelieveLimits(plan.estimatedTokens.toLong(), plan.estimatedBytes, chat)

    private fun canRelieveLimits(tokens: Long, bytes: Long, budget: RequestBudget) =
        tokens - headerTokens >= budget.inputTokens.toLong() - budget.inputLimit &&
            (needBytes == 0L || bytes - headerBytes >= budget.bodyBytes - budget.bodyLimit)

    fun considerPhase(tokens: Long, bytes: Long) = chat == null ||
        if (directed) tokens > headerTokens + expected(tokens)
        else policy.considerPhase(tokens - headerTokens - expected(tokens), canRelieveLimits(tokens, bytes, chat), chat)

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
                val target = expected(plan.estimatedTokens.toLong())
                // Never ask for a partial handoff when even a terse description would exceed the cap.
                val bounded = target >= 96 && plan.estimatedTokens <= target * 32
                val projection = plan.projection.copy(summaryTarget = target)
                val messages = compressionMessages(projection.render(), buildCompressPrompt(plan.instructions, targetTokens = target))
                val budget = meter.prepareCompressionStep(messages, params, provider, strictInputTokens).budget
                if (budget.fits && bounded) {
                    val measured = plan.copy(
                        projection = projection, inputTokens = budget.inputTokens,
                        estimatedNetTokens = plan.estimatedTokens - headerTokens - target,
                    )
                    if (plan.batch != null && sufficient(plan.estimatedTokens.toLong(), plan.estimatedBytes)) {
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
        if ((manual || directed) && best == null && overflow != null) {
            overflow.requireFits()
            throw ContextStateException("HANDOFF_OUTPUT_LIMIT", "当前输出上限不足以可靠交接所选材料")
        }
        return best
    }
}
