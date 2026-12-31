package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.core.TokenDetails
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.routeKey

/** A host can supply a verified quote, not a catalogue lookup by model name. */
class TargetQuote(target: LocalExecutionTarget, private val rates: RequestRates) {
    private val route = target.routeKey()
    fun forTarget(target: LocalExecutionTarget): RequestRates? = rates.takeIf { route == target.routeKey() }
}

enum class ChargeItem { INPUT, CACHE_READ, CACHE_WRITE, OUTPUT }
enum class TierMode { WHOLE, EXCESS }
enum class TierExposure { BELOW, POSSIBLE, ABOVE }

class LongInputTier(
    val above: Int,
    val multiplier: Double,
    val mode: TierMode,
    val items: Set<ChargeItem> = setOf(ChargeItem.INPUT, ChargeItem.CACHE_READ, ChargeItem.CACHE_WRITE),
) {
    init {
        require(above > 0 && multiplier.isFinite() && multiplier >= 1 && items.isNotEmpty())
        // Output has no "excess input" portion.
        require(mode == TierMode.WHOLE || ChargeItem.OUTPUT !in items)
    }

    fun exposure(input: IntRange) = when {
        input.first > above -> TierExposure.ABOVE
        input.last > above -> TierExposure.POSSIBLE
        else -> TierExposure.BELOW
    }
}

/** Units of ordinary input, not currency. Null means unpriced, not free. */
data class PriceRange(val low: Double, val high: Double = low) {
    operator fun plus(other: PriceRange) = PriceRange(low + other.low, high + other.high)
}

data class RequestCharge(val input: PriceRange?, val output: Double?) {
    val total get() = if (input != null && output != null) input + PriceRange(output) else null
}

class RequestRates(
    val cacheRead: Double? = null,
    val cacheWrite: Double? = null,
    val output: Double? = null,
    val tier: LongInputTier? = null,
) {
    init {
        require(listOfNotNull(cacheRead, cacheWrite, output).all { it.isFinite() && it >= 0 })
    }

    /** The adapters already split off thinking. Never add cached tokens to input or thinking to completion. */
    fun reported(details: TokenDetails): RequestCharge {
        val input = details.input?.takeIf { details.consistentInput() }
        val tokens = details.output?.takeIf { it >= 0 }?.toLong()
        val thinking = details.thinking ?: 0
        val outputRate = when {
            tier == null || ChargeItem.OUTPUT !in tier.items -> output
            input == null -> null
            input > tier.above -> output?.times(tier.multiplier)
            else -> output
        }
        val completion = when {
            tokens == null || thinking < 0 -> null
            tokens + thinking == 0L -> 0.0
            else -> outputRate?.times(tokens + thinking)
        }
        val read = details.cacheRead
        // Only a verified read + remainder establishes zero writes. A partial
        // split can still calibrate size without being sufficient to price it.
        val write = details.cacheWrite ?: 0.takeIf { details.uncached != null }
        val charge = if (input != null && read != null && write != null) inputCharge(input, read, write) else null
        return RequestCharge(charge, completion)
    }

    /** Forecast only. Vary reuse and (when charged) creation, never bill rebuild a second time. */
    fun forecast(input: IntRange, reusable: Int): PriceRange? {
        val estimates = buildList {
            for (size in listOf(input.first, input.last)) {
                for (read in listOf(0, minOf(size, reusable))) {
                    add(inputCharge(size, read, 0) ?: return null)
                    if (cacheWrite != null) add(inputCharge(size, read, size - read) ?: return null)
                }
            }
        }
        return PriceRange(estimates.minOf { it.low }, estimates.maxOf { it.high })
    }

    // A comparable path, not a bill. If creation is priced, assume new tokens are written.
    fun projected(size: Int, reusable: Int): Double? {
        val read = reusable.coerceIn(0, size)
        return inputCharge(size, read, if (cacheWrite != null) size - read else 0)?.high
    }

    /** Independent, uncached ordinary summary input. No assumed cache writes or free output. */
    internal fun summary(size: Int, expected: Int): Double? {
        val charge = inputCharge(size, 0, 0) ?: return null
        val rate = output ?: return null
        val scale = if (tier != null && size > tier.above && ChargeItem.OUTPUT in tier.items) tier.multiplier else 1.0
        return charge.high + expected * rate * scale
    }

    private fun inputCharge(size: Int, read: Int, write: Int): PriceRange? {
        if (read < 0 || write < 0 || read.toLong() + write > size) return null
        val ordinary = size - read - write
        val readRate = cacheRead ?: if (read == 0) 0.0 else return null
        val writeRate = cacheWrite ?: if (write == 0) 0.0 else return null
        val base = ordinary + read * readRate + write * writeRate
        if (tier == null || size <= tier.above) return PriceRange(base)
        val affected = if (tier.mode == TierMode.WHOLE) size else size - tier.above
        // A usage report gives counts, not which cache class occupied the excess tail.
        // Bound that surcharge instead of silently assuming all excess was ordinary input.
        fun surcharge(item: ChargeItem, rate: Double) = if (item in tier.items) rate * (tier.multiplier - 1) else 0.0
        val portions = listOf(
            surcharge(ChargeItem.INPUT, 1.0) to ordinary,
            surcharge(ChargeItem.CACHE_READ, readRate) to read,
            surcharge(ChargeItem.CACHE_WRITE, writeRate) to write,
        ).sortedBy { it.first }
        fun cost(order: List<Pair<Double, Int>>): Double {
            var remaining = affected
            var amount = base
            for ((rate, count) in order) {
                val used = minOf(count, remaining)
                amount += rate * used
                remaining -= used
            }
            return amount
        }
        return PriceRange(cost(portions), cost(portions.asReversed()))
    }
}

/** Per-turn counters only. There is no second bill or read-back of the asynchronous usage table. */
data class AttemptTotals(
    val attempts: Int = 0,
    val missing: Int = 0,
    val incomplete: Int = 0,
    val known: PriceRange? = null,
)

class AttemptPrices(private val rates: RequestRates?) {
    var totals = AttemptTotals()
        private set

    fun observe(usage: TokenUsage?, continued: Boolean): RequestCharge? {
        // A combined total cannot be put through a per-request tier as one large request.
        val price = if (usage?.partial == false && !(continued && rates?.tier != null)) {
            usage.details?.let { rates?.reported(it) }
        } else null
        val amount = price?.total ?: price?.input ?: price?.output?.let { PriceRange(it) }
        totals = AttemptTotals(
            attempts = totals.attempts + 1,
            missing = totals.missing + if (usage == null) 1 else 0,
            incomplete = totals.incomplete + if (price?.total == null) 1 else 0,
            known = if (amount == null) totals.known else totals.known?.plus(amount) ?: amount,
        )
        return price
    }
}
