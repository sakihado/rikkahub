package me.rerere.ai.provider.providers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.core.sum
import me.rerere.ai.provider.providers.claude.ClaudeStreamDecoder
import me.rerere.ai.provider.providers.google.GoogleStreamDecoder
import me.rerere.ai.provider.providers.google.InteractionsStreamDecoder
import me.rerere.ai.provider.providers.openai.ChatCompletionsStreamDecoder
import me.rerere.ai.provider.providers.openai.ResponseApiStreamDecoder
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamChunkDecoder
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageDecodersTest {
    private fun parse(raw: String) = Json.parseToJsonElement(raw).jsonObject

    private fun StreamChunkDecoder.bill(event: String, data: String) = accept(SseEvent(event = event, data = data))
        .chunks.filterIsInstance<StreamChunk.Usage>().single().usage

    @Test fun `malformed input fields cannot turn into a credible partial report`() {
        fun chat(miss: String) = parse("""{"prompt_tokens":100,"prompt_cache_hit_tokens":80,"prompt_cache_miss_tokens":$miss}""")
            .openAiUsage(false)
        for (value in listOf("-1", "2147483648", "1e80", "20.00000000000000001", "true", "{}", "[]", "null", "\"bad\"")) {
            val bad = chat(value)
            assertEquals(100, bad.reportedInput)
            assertEquals(80, bad.details?.cacheRead)
            assertNull(bad.details?.uncached)
            assertFalse(value, checkNotNull(bad.details).consistentInput())
            assertNull(bad.cacheHitRate)
        }
        for (value in listOf("20", "20.000", "0.2e2", "\"20\"")) assertEquals(0.8, chat(value).cacheHitRate)
        assertEquals(21, chat("21.0").details?.uncached)
        assertNull(chat("21.0").cacheHitRate)
        // Old serialized details and genuine omissions remain valid without a synthetic cache split.
        val legacy = Json.decodeFromString<TokenUsage>("""{"promptTokens":100,"details":{"input":100}}""")
        assertTrue(checkNotNull(legacy.details).consistentInput())
        assertNull(legacy.cacheHitRate)
        assertFalse("inputIssues" in Json.encodeToString(legacy))
    }

    @Test fun `an invalid update replaces an older counter and only the matching field repairs it`() {
        fun fragment(fields: String) = parse("{$fields}").openAiUsage(false)
        val first = fragment(""""prompt_tokens":100,"cached_tokens":40,"prompt_cache_miss_tokens":60""")
        val bad = first.merge(fragment(""""cached_tokens":-1,"prompt_cache_miss_tokens":1.2"""))
        val corrected = bad.merge(fragment(""""cached_tokens":0""")).merge(fragment(""""completion_tokens":10"""))
        assertEquals(0, corrected.details?.cacheRead)
        assertNull(corrected.cacheHitRate)
        val fixed = corrected.merge(fragment(""""prompt_cache_miss_tokens":100"""))
        assertEquals(0.0, fixed.cacheHitRate)
        assertEquals(10, fixed.completionTokens)
        val invalidTotal = fixed.merge(fragment(""""prompt_tokens":2147483648"""))
        assertNull(invalidTotal.reportedInput)
        assertNull(invalidTotal.cacheHitRate)
        assertEquals(0.0, invalidTotal.merge(fragment(""""prompt_tokens":100""")).cacheHitRate)
        assertNull(first.sum(bad)?.sum(first)?.cacheHitRate)
        assertEquals(0.4, first.sum(first)?.cacheHitRate)
    }

    @Test fun `an invalid read alias cannot be hidden by a valid alias or an output update`() {
        val stream = ChatCompletionsStreamDecoder()
        fun frame(fields: String) = stream.bill("message", """{"id":"a","choices":[],"usage":{$fields}}""")
        val first = frame(""""prompt_tokens":100,"prompt_tokens_details":{"cached_tokens":80},"prompt_cache_hit_tokens":-1""")
        val later = first.merge(frame(""""completion_tokens":11"""))
        assertEquals(80, later.details?.cacheRead)
        assertEquals(100, later.reportedInput)
        assertNull(later.cacheHitRate)
        assertEquals(0.8, later.merge(frame(""""prompt_cache_hit_tokens":80""")).cacheHitRate)
    }

    @Test fun `responses and both Google streams distinguish malformed reads from missing and zero`() {
        val responses = ResponseApiStreamDecoder().bill("response.completed",
            """{"type":"response.completed","response":{"usage":{"input_tokens":50,"cached_tokens":3,"input_tokens_details":{"cached_tokens":-1}}}}""")
        assertEquals(50, responses.reportedInput)
        assertEquals(3, responses.details?.cacheRead)
        assertFalse(checkNotNull(responses.details).consistentInput())
        val google = GoogleStreamDecoder("id", "model")
        val bad = google.bill("message", """{"usageMetadata":{"promptTokenCount":50,"cachedContentTokenCount":2.5}}""")
        assertFalse(checkNotNull(bad.details).consistentInput())
        assertEquals(0.0, bad.merge(google.bill("message", """{"usageMetadata":{"cachedContentTokenCount":0}}""")).cacheHitRate)
        val interactions = InteractionsStreamDecoder()
        val start = interactions.bill("interaction.created", """{"usage":{"total_input_tokens":50,"total_cached_tokens":2147483648}}""")
        val partial = start.merge(interactions.bill("interaction.status_update", """{"usage":{"total_output_tokens":3}}"""))
        assertFalse(checkNotNull(partial.details).consistentInput())
        val end = partial.merge(interactions.bill("interaction.completed", """{"usage":{"total_cached_tokens":10}}"""))
        assertEquals(0.2, end.cacheHitRate)
        assertEquals(3, end.completionTokens)
    }

    @Test fun `Claude recomputes the full denominator only after a valid correction`() {
        val stream = ClaudeStreamDecoder()
        val start = stream.bill("message_start",
            """{"message":{"usage":{"input_tokens":5,"cache_read_input_tokens":5,"cache_creation_input_tokens":0}}}""")
        assertEquals(0.5, start.cacheHitRate)
        val invalid = start.merge(stream.bill("message_delta", """{"usage":{"cache_creation_input_tokens":-1}}"""))
            .merge(stream.bill("message_delta", """{"usage":{"output_tokens":2}}"""))
        assertNull(invalid.reportedInput)
        assertEquals(2, invalid.completionTokens)
        assertNull(invalid.cacheHitRate)
        val fixed = invalid.merge(stream.bill("message_delta", """{"usage":{"cache_creation_input_tokens":0}}"""))
        assertEquals(10, fixed.reportedInput)
        assertEquals(0.5, fixed.cacheHitRate)
        val overflow = stream.bill("message_delta", """{"usage":{"cache_creation_input_tokens":2147483647}}""")
        assertNull(overflow.reportedInput)
        assertFalse(checkNotNull(overflow.details).consistentInput())
    }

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
