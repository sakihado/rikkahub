package me.rerere.ai.util

import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.ClientCompatRegistry
import me.rerere.ai.provider.ClientCompatVersions
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Test

class RequestHeadersTest {
    @Test
    fun `mergeCustomHeaders should use provider headers when no request headers`() {
        val provider = ProviderSetting.OpenAI(
            customHeaders = listOf(
                CustomHeader("User-Agent", "provider-agent"),
                CustomHeader("X-Title", "provider-title"),
            )
        )

        val headers = provider.mergeCustomHeaders()

        assertEquals(listOf("provider-agent"), headers.values("User-Agent"))
        assertEquals(listOf("provider-title"), headers.values("X-Title"))
    }

    @Test
    fun `mergeCustomHeaders should let request headers override provider headers`() {
        val provider = ProviderSetting.OpenAI(
            customHeaders = listOf(
                CustomHeader("User-Agent", "provider-agent"),
                CustomHeader("X-Title", "provider-title"),
            )
        )

        val headers = provider.mergeCustomHeaders(
            listOf(CustomHeader("user-agent", "model-agent"))
        )

        assertEquals(listOf("model-agent"), headers.values("User-Agent"))
        assertEquals(listOf("provider-title"), headers.values("X-Title"))
    }

    @Test
    fun `mergeCustomHeaders should ignore blank header names`() {
        val provider = ProviderSetting.OpenAI(
            customHeaders = listOf(CustomHeader("", "value"))
        )

        assertEquals(0, provider.mergeCustomHeaders().size)
    }

    @Test
    fun `mergeCustomHeaders should layer clientCompat preset below provider and request headers`() {
        val provider = ProviderSetting.OpenAI(
            clientCompat = ClientCompatProfile.CODEX,
            customHeaders = listOf(CustomHeader("version", "custom-version")),
        )

        val defaultMerged = provider.mergeCustomHeaders()
        assertEquals(
            listOf(ClientCompatRegistry.userAgentFor(ClientCompatProfile.CODEX)),
            defaultMerged.values("User-Agent"),
        )
        assertEquals(listOf(ClientCompatRegistry.CODEX_ORIGINATOR), defaultMerged.values("originator"))
        assertEquals(listOf("custom-version"), defaultMerged.values("version"))

        val requestOverridden = provider.mergeCustomHeaders(
            listOf(CustomHeader("user-agent", "request-override/${ClientCompatVersions.CODEX_CLI}"))
        )
        assertEquals(
            listOf("request-override/${ClientCompatVersions.CODEX_CLI}"),
            requestOverridden.values("User-Agent"),
        )
    }
}
