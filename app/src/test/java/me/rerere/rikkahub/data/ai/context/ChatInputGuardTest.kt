package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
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
    private val manager = ContextManager(provider) { _, _ -> error("unexpected paid handoff") }

    @Test
    fun `aggregate billing does not inflate the anchor cache or runway and normal observations resume`() = runTest {
        val params = TextGenerationParams(model)
        val messages = listOf(UIMessage.user("文".repeat(45000)))
        suspend fun raw(list: List<UIMessage>) = StepRequest(list, params).measure(provider, trackPrefix = true).budget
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
        val reply = UIMessage.assistant("ok").copy(legacyModelId = model.id, estimatedInput = 50000,
            windowKey = ContextHistory(chat).windowKey(chat), lastUsage = bill, usage = bill)
        val saved = chat.copy(messageNodes = chat.messageNodes + reply.toMessageNode())
        val stats = saved.usageSummary(1_000_000)
        assertEquals(bill, stats.lastRequest)
        assertEquals(bill, stats.branch)
        assertFalse(stats.reported)
        assertEquals(50001, stats.estimatedNext)
        val history = ContextHistory(prefix + reply + UIMessage.user("continue"), saved.contextState)
        val resumed = manager.prepare(history, { throw it }, chat = saved) {
            StepRequest(it.render(), TextGenerationParams(model)).measure(provider, trackPrefix = true)
        }
        assertEquals(resumed.budget.localTokens, resumed.budget.inputTokens)
        assertTrue(resumed.budget.inputTokens in 50000..51000)
        assertNull(resumed.budget.reportedBase)
        assertNull(resumed.record)
    }

    @Test
    fun `an advisory chat window never hides a larger explicit limit or weakens other request types`() = runTest {
        val route = model.copy(contextLength = 16000, providerContextLength = 32000, providerInputLimit = 30000)
        val params = TextGenerationParams(route, maxTokens = 2000)
        val state = ConversationContext(policy = ConversationContextPolicy(enabled = false))
        suspend fun prepare(size: Int, strict: Int? = null, target: Model = route) = manager.prepare(
            ContextHistory(listOf(UIMessage.user("文".repeat(size))), state.copy(policy = state.policy.copy(strictInputTokens = strict))),
            { throw it },
        ) { StepRequest(it.render(), params.copy(model = target)).measure(provider) }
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
