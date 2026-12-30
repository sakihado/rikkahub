package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.service.debugShape
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatInputGuardTest {
    private val provider = ProviderSetting.OpenAI(useResponseApi = true)
    private val model = Model(modelId = "sample", contextLength = 1_000_000, contextLengthExplicit = true)
    private val manager = ContextManager(provider, meter = AppRequestMeter) { _, _ -> error("unexpected paid handoff") }

    @Test
    fun `aggregate billing does not inflate the anchor cache or runway and normal observations resume`() = runTest {
        val params = TextGenerationParams(model)
        val messages = listOf(UIMessage.user("文".repeat(45000)))
        suspend fun raw(list: List<UIMessage>) = StepRequest(list, params).measure(provider, trackPrefix = true, meter = AppRequestMeter).budget
        val initial = raw(messages)
        val actual = initial.observation(TokenUsage(50000, 2))
        val calibrated = initial.forChat(null, actual)
        val aggregate = TokenUsage(200000, 9, cachedTokens = 195000)
        val appended = messages + UIMessage.assistant("答".repeat(3000))
        val next = raw(appended).forChat(null, calibrated.observation(aggregate))
        assertEquals(53006, next.inputTokens)
        assertNull(next.reportedBase)
        assertEquals(200000, next.ignoredInput)
        assertEquals(0, next.trend.error)
        assertEquals(0, next.trend.cacheRead)
        val repeated = raw(appended)
        val again = repeated.forChat(null, next.observation(aggregate))
        assertEquals(next.inputTokens, again.inputTokens)
        assertEquals(53456, repeated.forChat(null, again.observation(TokenUsage(53456, 5))).reportedBase)
        // A large new tool result is part of this request's forecast, not an unexplained jump.
        val large = raw(messages + UIMessage.user("新".repeat(150000))).forChat(null, actual)
        assertNull(checkNotNull(large.observation(aggregate)).fallback)
    }

    @Test
    fun `reopening a billed search cannot resurrect an outlier as a fresh input measurement`() = runTest {
        val prefix = listOf(UIMessage.user("文".repeat(50000)))
        val chat = Conversation.ofId(Uuid.random(), messages = prefix.map { it.toMessageNode() })
        val bill = TokenUsage(1_050_000, 4, totalTokens = 1_050_004)
        val params = TextGenerationParams(model)
        val sent = StepRequest(prefix, params).measure(provider, trackPrefix = true, meter = AppRequestMeter).budget
        val reply = UIMessage.assistant("ok").copy(
            executionSegments = listOf(ExecutionSegment(0, 1, provider.executionSource(model))),
            estimatedInput = sent.inputTokens, windowKey = sent.bindUsage(ContextHistory(chat).windowKey(chat)),
            stepCount = 1, committedPartCount = 1, lastUsage = bill, usage = bill,
        )
        val saved = chat.copy(messageNodes = chat.messageNodes + reply.toMessageNode())
        val stats = saved.usageSummary(1_000_000, provider.executionSource(model))
        assertEquals(bill, stats.lastRequest)
        assertEquals(bill, stats.branch)
        assertFalse(stats.reported)
        assertEquals(sent.inputTokens + 1, stats.estimatedNext)
        // Same UUID, different continuation domain: retain the bill but not the measured plan.
        val other = provider.copy(baseUrl = "https://other.invalid").executionSource(model)
        val switched = saved.usageSummary(1_000_000, other)
        assertEquals(bill, switched.lastRequest)
        assertFalse(switched.reported)
        assertEquals(ContextProjection(ContextHistory(saved)).historyTokens(), switched.estimatedNext)
        val question = UIMessage.user("continue")
        suspend fun reopen(answer: UIMessage, next: UIMessage = question): PreparedContext {
            val history = ContextHistory(prefix + answer + next, saved.contextState)
            return manager.prepare(history, { throw it }, chat = saved) {
                StepRequest(it.render(), params).measure(provider, trackPrefix = true, meter = AppRequestMeter)
            }
        }
        for (bad in listOf(TokenUsage(4000, 4), TokenUsage(50_000, 4, cachedTokens = 50_001))) {
            val prepared = reopen(reply.copy(lastUsage = bad))
            val ignored = prepared.budget
            val debug = prepared.request.debugShape("reopen", ignored)
            assertEquals(bad.promptTokens.toString(), debug["ignoredInput"].toString())
            assertEquals(ignored.localTokens.toString(), debug["localInputTokens"].toString())
            assertEquals("usage_outlier", ignored.inputBasis)
            assertEquals(bad.promptTokens, ignored.ignoredInput)
            assertNull(ignored.reportedBase)
            assertEquals(ignored.localTokens, ignored.inputTokens)
        }
        val margin = reopen(reply.copy(estimatedInput = sent.inputTokens + 1000)).budget
        assertEquals(margin.localTokens + 1000, margin.inputTokens)
        assertNull(margin.reportedBase)
        val recovered = reopen(reply.copy(estimatedInput = 4000, lastUsage = TokenUsage(51_000, 4)))
        assertEquals(51_000, recovered.budget.reportedBase)
        assertNull(reopen(reply.copy(lastUsage = null)).budget.reportedBase)
        val resumed = reopen(reply)
        assertEquals(bill.promptTokens, resumed.budget.ignoredInput)
        assertNull(reopen(reply.copy(windowKey = "invalid")).budget.ignoredInput)
        assertEquals(51_000, reopen(reply.copy(lastUsage = TokenUsage(51_000, 4))).budget.reportedBase)
        val noEstimate = reply.copy(estimatedInput = null, lastUsage = TokenUsage(200_000, 4))
        assertEquals(200_000, reopen(noEstimate, UIMessage.user("新".repeat(120_000))).budget.ignoredInput)
        assertEquals(resumed.budget.localTokens, resumed.budget.inputTokens)
        assertTrue(resumed.budget.inputTokens in 50000..51000)
        assertNull(resumed.budget.reportedBase)
        assertNull(resumed.record)
    }

    @Test
    fun `only newly sent native media can explain a large window report after reload`() = runTest {
        val bill = TokenUsage(1_050_000, 4, totalTokens = 1_050_004)
        val params = TextGenerationParams(model)
        val image = UIMessage.user("look").copy(parts = listOf(UIMessagePart.Image("data:image/png;base64,AQID")))
        suspend fun measure(history: List<UIMessage>) = StepRequest(history, params).measure(provider, trackPrefix = true, meter = AppRequestMeter).budget
        fun checkReport(history: List<UIMessage>, budget: RequestBudget, expected: Boolean) {
            val answer = UIMessage.assistant("ok").copy(
                lastUsage = bill, usage = bill, estimatedInput = budget.inputTokens, newInputMedia = budget.newMedia,
            )
            val restored = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(answer))
            val chat = Conversation.ofId(Uuid.random(), messages = (history + restored).map { it.toMessageNode() })
            val ui = chat.usageSummary(1_000_000)
            assertEquals(budget.observation(bill)?.fallback == null, ui.reported)
            assertEquals(expected, ui.reported)
            assertEquals(if (expected) bill.totalTokens else budget.inputTokens + 1, ui.window)
            assertEquals(bill, ui.turn)
            assertEquals(bill.promptTokens + history.sumOf { it.usage?.promptTokens ?: 0 }, ui.branch?.promptTokens)
        }
        val first = measure(listOf(image))
        checkReport(listOf(image), first, true)
        val prior = TokenUsage(1850, 2)
        val later = listOf(image, UIMessage.assistant("seen").copy(usage = prior), UIMessage.user("next"))
        checkReport(later, measure(later).forChat(null, first.observation(prior)), false)
        val edited = listOf(UIMessage.user("edited"), image)
        checkReport(edited, measure(edited).forChat(null, first.observation(prior)), false)
        val text = listOf(image.copy(parts = listOf(UIMessagePart.Text("already extracted"),
            UIMessagePart.Document("file:///note.txt", "note.txt", "text/plain"))))
        checkReport(text, measure(text), false)
    }

    @Test
    fun `an advisory chat window never hides a larger explicit limit or weakens other request types`() = runTest {
        val route = model.copy(contextLength = 16000, providerContextLength = 32000, providerInputLimit = 30000)
        val params = TextGenerationParams(route, maxTokens = 2000)
        val state = ConversationContext(policy = ConversationContextPolicy(enabled = false))
        suspend fun prepare(size: Int, strict: Int? = null, target: Model = route) = manager.prepare(
            ContextHistory(listOf(UIMessage.user("文".repeat(size))), state.copy(policy = state.policy.copy(strictInputTokens = strict))),
            { throw it },
        ) { StepRequest(it.render(), params.copy(model = target)).measure(provider, meter = AppRequestMeter) }
        val advisory = prepare(20000).budget
        assertEquals(14000, advisory.inputLimit)
        assertEquals(30000, advisory.chatSendLimit)
        assertTrue(advisory.canSendChat)
        assertFalse(advisory.fits)
        assertTrue(runCatching { advisory.requireFits() }.isFailure)
        assertTrue(runCatching { prepare(20000, strict = 19000) }.isFailure)
        assertTrue(runCatching { prepare(31000, target = route.copy(providerInputLimit = null)) }.isFailure)
        assertTrue(runCatching { prepare(20000, target = route.copy(providerInputLimit = 18000)) }.isFailure)
        val bytes = advisory.copy(bodyLimit = 16)
        assertFalse(bytes.canSendChat)
        assertEquals("REQUEST_BODY_TOO_LARGE", (runCatching { bytes.requireChatFits() }.exceptionOrNull() as ContextStateException).errorCode)
    }
}
