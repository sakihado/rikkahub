package me.rerere.ai.provider.providers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.merge
import me.rerere.ai.core.sum
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsageDecodersTest {
    private fun parse(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun `snapshots merge but requests add and unknown cache is not zero`() {
        val start = parse("""{"input_tokens":7,"cache_creation_input_tokens":3,"cache_read_input_tokens":10}""").claudeUsage()
        val end = parse("""{"output_tokens":8}""").claudeUsage()
        val request = start.merge(start).merge(end).merge(end)
        assertEquals(28, request.totalTokens)
        assertEquals(3, request.details?.cacheWrite)
        assertEquals(0.5, request.cacheHitRate)
        assertEquals(56, request.sum(request)?.totalTokens)
        assertEquals(20, request.sum(request)?.details?.cacheRead)
        val unknown = parse("""{"input_tokens":3,"output_tokens":1}""").openAiUsage(true)
        assertNull(unknown.cacheHitRate)
        assertNull(unknown.sum(request)?.details?.cacheRead)
        assertNull(unknown.sum(request)?.cacheHitRate)
    }

    @Test
    fun `reasoning is included once in each dialect`() {
        val usage = parse("""{"prompt_tokens":9,"completion_tokens":11,"completion_tokens_details":{"reasoning_tokens":8}}""")
            .openAiUsage(false)
        assertEquals(20, usage.totalTokens)
        assertEquals(8, usage.details?.thinking)
        assertEquals(3, usage.details?.output)
        val google = parse("""{"promptTokenCount":9,"candidatesTokenCount":3,"thoughtsTokenCount":8,"cachedContentTokenCount":0}""")
            .googleUsage(false)
        assertEquals(0.0, google.cacheHitRate)
        assertEquals(usage.completionTokens, google.completionTokens)
        assertEquals(usage.totalTokens, google.totalTokens)
    }
}
