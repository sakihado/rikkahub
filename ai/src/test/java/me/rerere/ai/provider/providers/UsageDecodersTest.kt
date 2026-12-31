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
    fun `input anchor includes cache reads and writes but never estimates missing counters from totals`() {
        val cached = parse("""{"input_tokens":7,"cache_creation_input_tokens":3,"cache_read_input_tokens":10}""").claudeUsage()
        assertEquals(20, cached.reportedInput)
        assertEquals(7, cached.details?.uncached)
        assertNull(cached.copy(partial = true).merge(cached).reportedInput)
        assertNull(parse("""{"input_tokens":7,"cache_read_input_tokens":10}""").claudeUsage().reportedInput)
        assertNull(parse("""{"total_tokens":100,"completion_tokens":10}""").openAiUsage(false).reportedInput)
        val hit = parse("""{"prompt_tokens":100,"prompt_cache_hit_tokens":80}""").openAiUsage(false)
        assertEquals(100, hit.reportedInput)
        assertEquals(0.8, hit.cacheHitRate)
        assertNull(hit.details?.uncached) // the provider did not report a complementary miss
    }

    @Test fun `an explicit miss is not replaced by an arithmetic remainder`() {
        val fields = UsageSnapshots()
        fields.accept(parse("""{"prompt_tokens":21000,"prompt_cache_hit_tokens":17000}"""))
        for (miss in listOf(700, 4001, 4000)) {
            val bill = fields.accept(parse("""{"prompt_cache_miss_tokens":$miss}""")).openAiUsage(false)
            assertEquals(21000, bill.reportedInput)
            assertEquals(miss, bill.details?.uncached)
            assertEquals(miss == 4000, bill.cacheHitRate != null)
            val outputOnly = fields.accept(parse("""{"completion_tokens":8}""")).openAiUsage(false)
            assertEquals(miss, bill.merge(outputOnly).details?.uncached)
            val fragment = parse("""{"prompt_cache_hit_tokens":17001}""").openAiUsage(false)
            assertEquals(miss, bill.merge(fragment).details?.uncached)
            assertNull(bill.merge(fragment).cacheHitRate)
        }
        val onlyMiss = parse("""{"prompt_tokens":21000,"prompt_cache_miss_tokens":700}""").openAiUsage(false)
        assertNull(onlyMiss.details?.cacheRead)
        assertNull(onlyMiss.cacheHitRate)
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

    @Test
    fun `legacy stream totals and reported zero survive duplicate and partial snapshots`() {
        val report = parse("""{"promptTokenCount":10,"candidatesTokenCount":2,"totalTokenCount":18,"cachedContentTokenCount":5}""").googleUsage(false)
        val merged = report.merge(report).merge(parse("""{"cachedContentTokenCount":0}""").googleUsage(false))
        assertEquals(12, merged.totalTokens)
        assertEquals(0, merged.cachedTokens)
        assertNull(merged.details?.uncached)
        assertEquals(0.0, merged.cacheHitRate)
        assertNull(parse("""{"input_tokens":7,"cache_creation_input_tokens":0}""").claudeUsage().details?.input)
    }

    @Test
    fun `split raw reports recompute cache denominator and separate thinking once per attempt`() {
        val snapshots = UsageSnapshots()
        snapshots.accept(parse("""{"input_tokens":5,"cache_read_input_tokens":8}"""))
        val delta = parse("""{"cache_creation_input_tokens":3,"output_tokens":4}""")
        val first = snapshots.accept(delta).claudeUsage()
        val duplicate = first.merge(snapshots.accept(delta).claudeUsage())
        assertEquals(20, duplicate.totalTokens)
        assertEquals(0.5, duplicate.cacheHitRate)
        assertNull(UsageSnapshots().accept(delta).claudeUsage().cacheHitRate)

        val stream = me.rerere.ai.provider.providers.google.GoogleStreamDecoder("test", "test")
        fun chunk(raw: String) = stream.accept(me.rerere.ai.provider.stream.SseEvent(
            data = """{"usageMetadata":$raw}""",
        )).chunks.filterIsInstance<me.rerere.ai.ui.StreamChunk.Usage>().single().usage
        chunk("""{"promptTokenCount":10,"thoughtsTokenCount":5}""")
        val measured = chunk("""{"candidatesTokenCount":3}""")
        assertEquals(8, measured.completionTokens)
        assertEquals(18, measured.totalTokens)
        assertEquals(3, measured.details?.output)
        assertEquals(5, measured.details?.thinking)
    }
}
