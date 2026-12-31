package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.TokenDetails
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationUsageTest {
    @Test fun `raw bills survive restart but only a credible bound input measures the window`() {
        val question = UIMessage.user("start").toMessageNode()
        val chat = Conversation.ofId(Uuid.random(), messages = listOf(question))
        val key = ContextHistory(chat).windowKey(chat) + ":1:digest:260000"
        fun summary(usage: TokenUsage, estimate: Int? = 260_000, bound: Boolean = true): ConversationUsage {
            val reply = UIMessage.assistant("done").copy(windowKey = key.takeIf { bound }, stepCount = 1,
                estimatedInput = estimate, lastUsage = usage, usage = usage)
            val stored = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(reply))
            return chat.copy(messageNodes = listOf(question, stored.toMessageNode())).usageSummary(300_000)
        }
        for (bill in listOf(TokenUsage(4000, 2), TokenUsage(600_000, 2), TokenUsage(260_000, 2, 260_001),
            TokenUsage(260_000, 2, details = TokenDetails(260_000, 700, 200_000)),
            TokenUsage(260_000, 2, partial = true))) {
            val stats = summary(bill)
            assertFalse(stats.reported)
            assertEquals(260_001, stats.estimatedNext)
            assertEquals(bill, stats.lastRequest)
            assertEquals(bill, stats.branch)
        }
        val normal = TokenUsage(260_000, 2)
        assertTrue(summary(normal, 8000).reported)
        val continued = summary(normal, null, bound = false)
        assertFalse(continued.reported)
        assertEquals(normal, continued.lastRequest)
    }

    @Test
    fun `last request, loop and branch are disjoint and changing siblings replaces rather than adds`() {
        fun answer(tokens: Int, last: Int) = UIMessage.assistant("$tokens").copy(
            usage = TokenUsage(tokens, 5, totalTokens = tokens + 5),
            lastUsage = TokenUsage(last, 2, totalTokens = last + 2),
        )
        val siblings = MessageNode(messages = listOf(answer(90, 45), answer(30, 20)))
        val chat = Conversation.ofId(Uuid.random(), messages = listOf(
            UIMessage.user("one").toMessageNode(), answer(10, 10).toMessageNode(),
            UIMessage.user("two").toMessageNode(), siblings,
        ))
        val first = chat.usageSummary(128)
        assertTrue(first.reported)
        assertEquals(47, first.window)
        assertEquals(45, first.lastRequest?.promptTokens)
        assertEquals(46, first.estimatedNext)
        assertEquals(95, first.turn?.totalTokens)
        assertEquals(110, first.branch?.totalTokens)
        val other = chat.copy(messageNodes = chat.messageNodes.dropLast(1) + siblings.copy(selectIndex = 1))
        assertEquals(50, other.usageSummary(128).branch?.totalTokens)
        val changed = other.copy(contextState = chat.contextState.copy(excludedMessages = setOf(siblings.messages[1].id)))
        assertFalse(changed.usageSummary(128).reported)
        assertEquals(50, changed.usageSummary(128).branch?.totalTokens)
    }

    @Test
    fun `measured input follows the actual prepared branch and missing final report estimates only fresh output`() {
        val first = UIMessage.user("one")
        val alt = UIMessage.user("alternate")
        val node = MessageNode(messages = listOf(first, alt))
        val chat = Conversation.ofId(Uuid.random(), messages = listOf(node))
        val key = ContextHistory(chat).windowKey(chat)
        val reply = UIMessage.assistant("done").copy(
            usage = TokenUsage(200, 10, totalTokens = 210, partial = true), stepCount = 2,
            windowKey = key, estimatedInput = 150, parts = listOf(
                me.rerere.ai.ui.UIMessagePart.Text("old".repeat(50)), me.rerere.ai.ui.UIMessagePart.Text("done"),
            ), outputStart = 1,
        )
        fun withAnswer(message: UIMessage) = chat.copy(messageNodes = listOf(node, message.toMessageNode()))
        val estimate = withAnswer(reply).usageSummary(256)
        assertFalse(estimate.reported)
        assertEquals(151, estimate.window)
        assertEquals(210, estimate.branch?.totalTokens)
        val measured = withAnswer(reply.copy(lastUsage = TokenUsage(152, 3)))
        assertTrue(measured.usageSummary(256).reported)
        val changed = measured.copy(messageNodes = listOf(node.copy(selectIndex = 1), measured.messageNodes.last()))
        assertFalse(changed.usageSummary(256).reported)
        assertEquals(ContextProjection(ContextHistory(changed)).historyTokens(), changed.usageSummary(256).window)
        val next = measured.copy(messageNodes = measured.messageNodes + UIMessage.user("next").toMessageNode())
        assertEquals(null, next.usageSummary(256).turn)
        assertFalse(next.usageSummary(256).reported)
    }

    @Test
    fun `only comparable native media reuse measured input without charging the old margin twice`() = runTest {
        val file = java.io.File.createTempFile("media", ".png")
        try {
            file.writeText("old")
            val provider = ProviderSetting.OpenAI(useResponseApi = false)
            val params = TextGenerationParams(Model(modelId = "chat"))
            val user = UIMessage.user("look").copy(parts = listOf(UIMessagePart.Image(file.toURI().toString())))
            val next = UIMessage.user("next")
            suspend fun measure(vararg messages: UIMessage, route: ProviderSetting = provider) =
                StepRequest(messages.toList(), params).measure(route, trackPrefix = true, meter = AppRequestMeter).budget
            val base = checkNotNull(measure(user).observation(TokenUsage(60000, 10)))
            val continued = measure(user, next).forChat(null, base)
            assertTrue(continued.inputTokens in 60001..60100)
            assertFalse(continued.copy(bodyLimit = 0).fits)
            assertEquals(null, measure(user, route = provider.copy(useResponseApi = true)).forChat(null, base).reportedBase)
            file.writeText("new content")
            assertEquals(null, measure(user, next).forChat(null, base).reportedBase)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `use a single durable input plus only replayed additions and forget a missing step`() = runTest {
        val provider = ProviderSetting.OpenAI(includeHistoryReasoning = false)
        val params = TextGenerationParams(Model(modelId = "chat", abilities = listOf(ModelAbility.TOOL)))
        val question = UIMessage.user("a".repeat(100))
        val reply = UIMessage.assistant("one").copy(stepCount = 3, usage = TokenUsage(9900, 30))
        val state = ConversationContext(policy = ConversationContextPolicy(enabled = false))
        val manager = ContextManager(provider, meter = AppRequestMeter) { _, _ -> error("disabled") }
        suspend fun prepare(answer: UIMessage, base: InputObservation? = null, user: UIMessage = question,
                            model: Model = params.model): RequestBudget {
            val history = ContextHistory(listOf(user, answer), state)
            return manager.prepare(history, { throw it }, base) { projection ->
                StepRequest(projection.render(), params.copy(model = model)).measure(provider, trackPrefix = true, meter = AppRequestMeter)
            }.budget
        }
        val first = prepare(reply)
        val tool = UIMessagePart.Tool("1", "read", "{}", output = listOf(UIMessagePart.Text("result")))
        val next = reply.copy(parts = reply.parts + UIMessagePart.Reasoning("hidden".repeat(200)) + tool,
            lastUsage = TokenUsage(700, 1000, details = TokenDetails(input = 700, cacheRead = 600)))
        val observation = first.observation(next.lastUsage)!!
        val corrected = prepare(next, observation)
        assertEquals(700 + estimateParts(listOf(tool)), corrected.inputTokens.toLong())
        assertEquals(700, corrected.reportedBase)
        val third = prepare(next.copy(parts = next.parts + UIMessagePart.Text("done")),
            corrected.observation(TokenUsage(800, 2)))
        assertEquals(801, third.inputTokens)
        assertEquals(null, corrected.observation(null))
        assertEquals(null, corrected.observation(TokenUsage(999, 3, details = TokenDetails(output = 3))))
        assertEquals(null, prepare(next, observation, model = params.model.copy(modelId = "different")).reportedBase)
        assertEquals(null, prepare(next, observation, question.copy(parts = listOf(UIMessagePart.Text("b".repeat(100))))).reportedBase)
        assertEquals(null, prepare(next.copy(parts = listOf(UIMessagePart.Text("two"), tool)), observation).reportedBase)
    }

    @Test
    fun `reopen uses final provider input plus replayed suffix not the whole tool turn or cumulative usage`() = runTest {
        val model = Model(modelId = "chat", contextLength = 900_000)
        val provider = ProviderSetting.OpenAI(useResponseApi = true)
        val state = ConversationContext(policy = ConversationContextPolicy(triggerTokens = 400_000))
        val old = listOf(UIMessage.user("source"), UIMessage.assistant("文".repeat(420_000)), UIMessage.user("continue"))
        val chat = Conversation.ofId(Uuid.random(), messages = old.map { it.toMessageNode() }).copy(contextState = state)
        val prefixReply = UIMessage.assistant("前".repeat(17_000))
        val sent = StepRequest(old + prefixReply, TextGenerationParams(model)).measure(provider, trackPrefix = true, meter = AppRequestMeter)
        val answer = prefixReply.copy(
            executionSegments = listOf(ExecutionSegment(0, 2, provider.executionSource(model))), lastUsage = TokenUsage(260_000, 5300), usage = TokenUsage(2_000_000, 30_000),
            parts = listOf(UIMessagePart.Text("前".repeat(17_000)), UIMessagePart.Text("答".repeat(5000))),
            outputStart = 1, stepCount = 21, committedPartCount = 2, windowKey = sent.budget.bindUsage(ContextHistory(chat).windowKey(chat)),
        )
        val restored = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(answer))
        val question = UIMessage.user("问".repeat(114))
        val events = mutableListOf<String>()
        val manager = ContextManager(provider, trace = { name, _ -> events += name }, meter = AppRequestMeter) { _, _ ->
            throw AssertionError("unverified pressure must not cause a paid request")
        }
        suspend fun prepare(reply: UIMessage, prefix: List<UIMessage> = old, route: Model = model): PreparedContext {
            val history = ContextHistory(prefix + reply + question, state)
            return manager.prepare(history, { throw it }, chat = chat) {
                StepRequest(it.render(), TextGenerationParams(route)).measure(provider, trackPrefix = true, meter = AppRequestMeter)
            }
        }
        // Same bound prefix, raw bill and model. A single missing or excess token in a
        // complete partition must not resurrect the discount or verify a paid handoff.
        for (details in listOf(
            TokenDetails(260_000, 59_999, 200_000), TokenDetails(260_000, 60_001, 200_000),
            TokenDetails(260_000, cacheRead = 200_000, inputIssues = setOf(TokenDetails.InputIssue.UNCACHED)),
        )) {
            val bill = TokenUsage(260_000, 5300, details = details)
            val saved = JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(answer.copy(lastUsage = bill)))
            assertEquals(bill, saved.lastUsage)
            events.clear()
            val rejected = prepare(saved)
            assertEquals(260_000, rejected.budget.ignoredInput)
            assertEquals(null, rejected.budget.reportedBase)
            assertEquals(rejected.budget.localTokens, rejected.budget.inputTokens)
            assertFalse(rejected.budget.restored)
            assertTrue("unverified_input" in events)
        }
        val next = prepare(restored)
        assertTrue(next.budget.localTokens > 440_000)
        assertEquals(265_120, next.budget.inputTokens)
        assertEquals("last_usage", next.budget.inputBasis)
        assertEquals(260_000, next.budget.reportedBase)
        assertFalse(next.budget.trend.warm)
        assertEquals(null, next.record)
        val edited = old.first().copy(parts = listOf(UIMessagePart.Text("edited")))
        assertEquals(null, prepare(restored, listOf(edited) + old.drop(1)).budget.reportedBase)
        assertEquals(null, prepare(restored, route = model.copy(id = Uuid.random())).budget.reportedBase)
        assertEquals(null, prepare(restored.copy(lastUsage = null)).budget.reportedBase)
        assertTrue("unverified_input" in events)
        val raw = next.request.measure(provider, trackPrefix = true, meter = AppRequestMeter).budget
        val sourced = restored
        assertFalse(prepare(restored.copy(executionSegments = emptyList(), legacyModelId = model.id)).budget.restored)
        assertFalse(prepare(restored.copy(windowKey = ContextHistory(chat).windowKey(chat))).budget.restored)
        val changed = next.request.copy(params = next.request.params.copy(customBody = listOf(CustomBody("instructions", JsonPrimitive("changed")))))
        assertFalse(changed.measure(provider, trackPrefix = true, meter = AppRequestMeter).restoreUsage(ContextHistory(old + restored + question, state), chat, provider).restored)
        val historyWithSource = ContextHistory(old + sourced + question, state)
        val prepared = PreparedModelRequest(next.request.copy(messages = historyWithSource.active), raw)
        assertTrue(prepared.restoreUsage(historyWithSource, chat, provider.copy(name = "renamed")).restored)
        assertFalse(prepared.restoreUsage(historyWithSource, chat, provider.copy(baseUrl = "https://other.example")).restored)
        val live = checkNotNull(raw.observation(TokenUsage(264_000, 20)))
        assertEquals(0, live.trend.error)
        assertEquals(264_000, raw.forChat(null, live).inputTokens)
        // A restored observation can suppress a soft preference, never override a hard channel cap.
        val over = raw.copy(inputLimit = 400_000)
        val history = ContextHistory(old + restored + question, state)
        assertFalse(PreparedModelRequest(next.request, over).restoreUsage(history, chat, provider).fits)
    }

    @Test
    fun `capacity provenance and strict input are independent of the soft trigger and output reserve`() = runTest {
        val legacy = JsonInstant.decodeFromString<Model>("""{"contextLength":1000000}""")
        assertEquals(WindowSource.UNKNOWN, legacy.inputCapacity().source)
        assertEquals(null, legacy.inputCapacity().window)
        assertEquals(WindowSource.USER, legacy.copy(contextLengthExplicit = true).inputCapacity().source)
        val catalog = Model(modelId = "claude-sonnet-5")
        assertEquals(WindowSource.CATALOG, catalog.inputCapacity().source)
        val channel = catalog.copy(contextLength = 32000, providerContextLength = 12000, providerInputLimit = 10000)
        assertEquals(WindowSource.PROVIDER, channel.inputCapacity().source)
        assertEquals(10000, channel.inputCapacity(1000).available)
        assertEquals(8000, channel.inputCapacity(4000).available)
        assertEquals(6500, channel.inputCapacity(4000, strict = 6500).available)
        assertEquals(10000, catalog.copy(providerInputLimit = 10000).inputCapacity(4000).available)
        val policy = readContext("""{"policy":{"enabled":false,"triggerTokens":8000}}""", emptyList()).policy
        assertEquals(null, policy.strictInputTokens)
        val history = ContextHistory(listOf(UIMessage.user("z".repeat(6000))),
            ConversationContext(policy = policy.copy(strictInputTokens = 1200)))
        val blocked = runCatching {
            ContextManager(null) { _, _ -> error("no paid fallback") }.prepare(history, { throw it }) {
                StepRequest(it.render(), TextGenerationParams(channel)).measure(null)
            }
        }.exceptionOrNull()
        assertEquals("INPUT_WINDOW_EXCEEDED", (blocked as ContextStateException).errorCode)
    }
}
