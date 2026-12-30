package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.TokenDetails
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.data.ai.context.AttemptPrices
import me.rerere.rikkahub.data.ai.context.ContextResearch
import me.rerere.rikkahub.data.ai.context.ResearchEvent
import me.rerere.rikkahub.data.ai.context.ResearchStage
import me.rerere.rikkahub.data.ai.context.PriceRange
import me.rerere.rikkahub.data.ai.context.RequestRates
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.dao.DayCount
import me.rerere.rikkahub.data.db.dao.ModelUsage
import me.rerere.rikkahub.data.db.dao.SourceUsage
import me.rerere.rikkahub.data.db.dao.UsageBucket
import me.rerere.rikkahub.data.db.dao.UsageRecordDAO
import me.rerere.rikkahub.data.db.dao.UsageTotals
import me.rerere.rikkahub.data.db.entity.UsageRecordEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class UsageRecorderTest {
    private val dao = FakeUsageRecordDAO()
    private val setting = ProviderSetting.OpenAI()
    private val model = Model(modelId = "gpt-test", displayName = "Test")
    private val params = TextGenerationParams(model = model)
    private val tag = UsageTag(UsageSource.CHAT, assistantId = Uuid.random(), conversationId = Uuid.random())

    private fun TestScope.recorder() = UsageRecorder(dao, this)

    @Test
    fun `generateText records the usage with its tag`() = runTest {
        val details = me.rerere.ai.core.TokenDetails(input = 10, cacheRead = 4, output = 2)
        val provider = FakeProvider(result = TokenUsage(promptTokens = 10, completionTokens = 2, cachedTokens = 4, details = details))

        recorder().wrap(provider, tag).generateText(setting, emptyList(), params)
        testScheduler.advanceUntilIdle()

        val record = dao.records.single()
        assertEquals(me.rerere.rikkahub.utils.JsonInstant.encodeToString(details), record.details)
        assertEquals(UsageSource.CHAT.name, record.source)
        assertEquals(setting.id.toString(), record.providerId)
        assertEquals(model.id.toString(), record.modelId)
        assertEquals("gpt-test", record.modelName)
        assertEquals(tag.assistantId.toString(), record.assistantId)
        assertEquals(tag.conversationId.toString(), record.conversationId)
        assertEquals(listOf(10, 2, 4), listOf(record.promptTokens, record.completionTokens, record.cachedTokens))
    }

    @Test
    fun `compression records cache categories separately from the chat attempt`() = runTest {
        val details = me.rerere.ai.core.TokenDetails(input = 10, uncached = 3, cacheRead = 5, cacheWrite = 2, output = 1)
        val provider = FakeProvider(result = TokenUsage(10, 1, 5, 11, details))
        val recorder = recorder()
        for (source in listOf(UsageSource.CHAT, UsageSource.COMPRESSION)) {
            recorder.wrap(provider, tag.copy(source = source)).generateText(setting, emptyList(), params)
        }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("CHAT", "COMPRESSION"), dao.records.map { it.source })
        assertEquals(me.rerere.rikkahub.utils.JsonInstant.encodeToString(details), dao.records.last().details)
    }

    @Test
    fun `retry prices the failed stream once before asynchronous writes and keeps summary separate`() = runTest {
        val rates = RequestRates(0.05, 1.25, 5.0)
        val chat = AttemptPrices(rates)
        val summary = AttemptPrices(rates)
        val recorder = recorder()
        val usage = TokenUsage(100, 3, 80, details = TokenDetails(100, 0, 80, 20, 2, 1))
        var attempts = 0
        val provider = FakeProvider(result = usage, chunks = flow {
            attempts++
            if (attempts == 2) error("no report")
            emit(StreamChunk.Usage(usage))
            emit(StreamChunk.Usage(usage))
            if (attempts == 1) error("broken after reporting")
        })
        val attemptsLog = mutableListOf<ResearchEvent>()
        val research = ContextResearch({ true }, { attemptsLog += it }, { error("lost observation") })
        val main = recorder.wrap(provider, tag, chat) { research }
        val ids = List(3) { Uuid.random() }
        for ((n, id) in ids.withIndex()) {
            kotlinx.coroutines.withContext(me.rerere.ai.provider.GenerationBinding({}, null, id)) {
                assertEquals(n == 2, runCatching { main.streamText(setting, emptyList(), params).toList() }.isSuccess)
            }
        }
        recorder.wrap(provider, tag.copy(source = UsageSource.COMPRESSION), summary) { research }
            .generateText(setting, emptyList(), params)
        val pairs = attemptsLog.filterIsInstance<ResearchEvent.Attempt>().chunked(2)
        assertEquals(4, pairs.size)
        assertTrue(pairs.all { (start, end) -> start.stage == ResearchStage.DISPATCH && start.attemptId == end.attemptId })
        assertEquals(ids, pairs.filterNot { it.first().summary }.map { it.first().attemptId })
        val results = pairs.map { it.last() }
        assertEquals(listOf(29.0, null, 29.0, 29.0), results.map { it.priceLow })
        assertEquals(listOf(15.0, null, 15.0, 15.0), results.map { it.outputCost })
        assertEquals(listOf(80, null, 80, 80), results.map { it.cacheRead })
        assertEquals(results.last(), results.single { it.summary })
        assertTrue(dao.records.isEmpty())
        assertEquals(3, chat.totals.attempts)
        assertEquals(1, chat.totals.missing)
        assertEquals(1, chat.totals.incomplete)
        assertEquals(PriceRange(88.0), chat.totals.known)
        assertEquals(PriceRange(44.0), summary.totals.known)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("CHAT", "CHAT", "COMPRESSION"), dao.records.map { it.source })
    }

    @Test
    fun `stream records the merged usage once`() = runTest {
        val provider = FakeProvider(
            chunks = flow {
                emit(StreamChunk.Usage(TokenUsage(promptTokens = 10)))
                emit(StreamChunk.TextDelta("text", "hi"))
                emit(StreamChunk.Usage(TokenUsage(completionTokens = 5, cachedTokens = 3)))
            }
        )

        val chunks = recorder().wrap(provider, tag).streamText(setting, emptyList(), params).toList()
        testScheduler.advanceUntilIdle()

        assertEquals(3, chunks.size)
        val record = dao.records.single()
        assertEquals(listOf(10, 5, 3), listOf(record.promptTokens, record.completionTokens, record.cachedTokens))
    }

    @Test
    fun `stream cancelled midway still records usage received so far`() = runTest {
        val provider = FakeProvider(
            chunks = flow {
                emit(StreamChunk.Usage(TokenUsage(promptTokens = 10)))
                emit(StreamChunk.TextDelta("text", "hi"))
                awaitCancellation()
            }
        )

        recorder().wrap(provider, tag).streamText(setting, emptyList(), params).take(2).toList()
        testScheduler.advanceUntilIdle()

        assertEquals(10, dao.records.single().promptTokens)
    }

    @Test
    fun `requests without usage are not recorded`() = runTest {
        val recorder = recorder()
        recorder.wrap(FakeProvider(result = null), tag).generateText(setting, emptyList(), params)
        recorder.wrap(FakeProvider(chunks = flow { emit(StreamChunk.TextDelta("text", "hi")) }), tag)
            .streamText(setting, emptyList(), params).toList()
        testScheduler.advanceUntilIdle()

        assertTrue(dao.records.isEmpty())
    }
}

internal class FakeUsageRecordDAO : UsageRecordDAO {
    val records = mutableListOf<UsageRecordEntity>()

    override suspend fun insert(record: UsageRecordEntity) {
        records += record
    }

    override suspend fun getTotals(since: Long) = UsageTotals()

    override suspend fun getTotalsByBucket(format: String, since: Long) = emptyList<UsageBucket>()

    override suspend fun getTotalsByModel(since: Long) = emptyList<ModelUsage>()

    override suspend fun getRequestCountPerDay(source: String, since: Long) = emptyList<DayCount>()

    override suspend fun getTotalsBySource(since: Long) = emptyList<SourceUsage>()
}

private class FakeProvider(
    private val result: TokenUsage? = null,
    private val chunks: Flow<StreamChunk> = flow {},
) : Provider<ProviderSetting.OpenAI> {
    override suspend fun listModels(providerSetting: ProviderSetting.OpenAI): List<Model> = emptyList()

    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ) = TextGenerationResult(
        id = "result",
        model = params.model.modelId,
        message = UIMessage.assistant(""),
        usage = result
    )

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = chunks
}
