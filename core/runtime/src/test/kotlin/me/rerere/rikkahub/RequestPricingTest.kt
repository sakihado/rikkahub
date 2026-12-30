package me.rerere.rikkahub

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.TokenDetails
import me.rerere.rikkahub.data.ai.context.AttemptPrices
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.context.ChargeItem
import me.rerere.rikkahub.data.ai.context.LongInputTier
import me.rerere.rikkahub.data.ai.context.PriceRange
import me.rerere.rikkahub.data.ai.context.RequestRates
import me.rerere.rikkahub.data.ai.context.TargetQuote
import me.rerere.rikkahub.data.ai.context.TierExposure
import me.rerere.rikkahub.data.ai.context.TierMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RequestPricingTest {
    private val flat = RequestRates(cacheRead = 0.05, cacheWrite = 1.25, output = 5.0)
    private fun tariff(mode: TierMode) = RequestRates(0.05, 1.25, 5.0, LongInputTier(272_000, 2.0, mode))

    @Test fun `whole request excess only and no tier give distinct answers at the same preference`() {
        fun price(rates: RequestRates, size: Int) = rates.reported(TokenDetails(size, size, 0, output = 0)).total
        for (rates in listOf(flat, tariff(TierMode.WHOLE), tariff(TierMode.EXCESS))) {
            assertEquals(PriceRange(271_000.0), price(rates, 271_000))
            assertEquals(PriceRange(272_000.0), price(rates, 272_000))
        }
        assertEquals(PriceRange(273_000.0), price(flat, 273_000))
        assertEquals(PriceRange(546_000.0), price(tariff(TierMode.WHOLE), 273_000))
        assertEquals(PriceRange(274_000.0), price(tariff(TierMode.EXCESS), 273_000))
        val uncertain = 271_000..273_000
        assertEquals(TierExposure.POSSIBLE, tariff(TierMode.WHOLE).tier!!.exposure(uncertain))
        assertEquals(PriceRange(271_000.0, 546_000.0), RequestRates(0.05, tier = tariff(TierMode.WHOLE).tier)
            .forecast(uncertain, reusable = 0))
    }

    @Test fun `read write reasoning and missing fields never become two full inputs or a free request`() {
        val usage = TokenDetails(276_000, 0, 272_000, 4_000, 100, 20)
        assertEquals(PriceRange(19_200.0), flat.reported(usage).total)
        assertEquals(PriceRange(37_800.0), tariff(TierMode.WHOLE).reported(usage).total)
        assertEquals(PriceRange(19_400.0, 24_200.0), tariff(TierMode.EXCESS).reported(usage).total)
        val outputOnly = RequestRates(0.05, 1.25, 5.0, LongInputTier(272_000, 2.0, TierMode.WHOLE, setOf(ChargeItem.OUTPUT)))
        assertEquals(PriceRange(19_800.0), outputOnly.reported(usage).total)
        assertNull(flat.reported(usage.copy(cacheRead = null)).input)
        assertNull(flat.reported(usage.copy(uncached = 1)).input)
        assertNull(flat.reported(usage.copy(output = null)).total)
        assertNull(RequestRates(cacheRead = 0.05).reported(usage).input)
        assertNull(RequestRates().forecast(100..100, 90))
        assertEquals(PriceRange(110_000.0), flat.reported(TokenDetails(50_000, 50_000, 0, output = 12_000)).total)
    }

    @Test fun `unknown internal splits cannot trigger a per-request tier on aggregate usage`() {
        val combined = TokenUsage(300_000, 10, details = TokenDetails(300_000, 300_000, 0, output = 10))
        val prices = AttemptPrices(tariff(TierMode.WHOLE))
        prices.observe(combined, continued = true)
        assertNull(prices.totals.known)
        assertEquals(1, prices.totals.incomplete)
        prices.observe(combined, continued = false)
        assertEquals(PriceRange(600_050.0), prices.totals.known)
        assertEquals(1, prices.totals.incomplete)
    }

    @Test fun `a quote cannot follow the same model name across actual routes`() {
        val setting = ProviderSetting.OpenAI(name = "same")
        val target = LocalExecutionTarget(Model(modelId = "same"), setting, false)
        val quote = TargetQuote(target, flat)
        assertEquals(flat, quote.forTarget(target.copy(stream = true)))
        assertNull(quote.forTarget(target.copy(setting = ProviderSetting.OpenAI(name = "same"))))
        assertNull(quote.forTarget(target.copy(setting = setting.copy(baseUrl = "https://elsewhere.invalid"))))
        assertNull(quote.forTarget(target.copy(model = Model(modelId = "same"))))
    }
}
