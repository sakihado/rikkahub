package me.rerere.rikkahub.ui.components.message

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.reasoningOptions
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.executionSource
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.ExecutionSegment
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.ui.components.ai.includingCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Instant

class ChatUiInteractionStateTest {
    @Test fun `opening the same picker respects folded efforts and never normalizes a selected maximum`() {
        val model = Model("grok-4.6", abilities = listOf(ModelAbility.REASONING))
        val p = TextGenerationParams(model = model, reasoningLevel = ReasoningLevel.MAX)
        val before = ProviderSetting.OpenAI(useResponseApi = true).reasoningOptions(p)
        val after = ProviderSetting.Grok().reasoningOptions(p)
        assertEquals(ReasoningLevel.MAX, before.selected)
        assertEquals(listOf(ReasoningLevel.XHIGH, ReasoningLevel.MAX), after.equivalent(ReasoningLevel.MAX))
        assertTrue(ReasoningLevel.MAX in after.controls)
        assertFalse(ReasoningLevel.XHIGH in after.controls)
        assertNull(after.declaredEfforts)
        assertTrue(ReasoningLevel.HIGH in after.controls)
        assertTrue(after.requests.getValue(ReasoningLevel.AUTO).fields.isEmpty())
        val minimum = ProviderSetting.Google(useInteractionsApi = true).reasoningOptions(
            p.copy(model = model.copy(modelId = "gemini-2.5-flash"), reasoningLevel = ReasoningLevel.OFF),
        )
        assertEquals("low", minimum.requested.fields["generation_config.thinking_level"])
    }

    @Test fun `context slider preserves a non preset batch count and an exact strict limit`() {
        val ticks = listOf(1, 2, 4, 8)
        assertEquals(listOf(1, 2, 4, 5, 8), ticks.includingCurrent(5))
        assertEquals(ticks, ticks.includingCurrent(8))
        assertEquals(60, (ticks + 40).includingCurrent(60).last())
        assertEquals(listOf(4100, 8000), listOf(8000).includingCurrent(4100))
    }

    @Test
    fun `missing steps preserve the last measured speed and context until reports resume`() {
        val page = ChatUiInteractionState()
        val reply = UIMessage.assistant("working")
        val usage = TokenUsage(100, 20, cachedTokens = 80)
        val measured = reply.copy(
            stepCount = 31, usage = TokenUsage(3000, 120), lastUsage = usage,
            generationTimeMs = 2000, finishedAt = reply.createdAt, stopReason = AssistantStopReason.RUNNING,
        )
        val node = MessageNode.of(measured)
        fun commit(message: UIMessage) = page.retain(listOf(node.copy(messages = listOf(message))))
        commit(measured) // No mounted row yet.
        val state = page.message(reply.id)
        val expected = InlineUsage(31, usage, 60f)
        assertEquals(expected, state.inlineUsage)
        val partial = TokenUsage(3000, 120, partial = true)
        val missing = measured.copy(stepCount = 32, usage = partial, lastUsage = null, generationTimeMs = 3000)
        commit(missing)
        assertEquals(expected, state.inlineUsage)
        commit(missing.copy(stepCount = 33, lastUsage = TokenUsage(200, 0)))
        assertEquals(expected, state.inlineUsage)
        assertEquals(expected, missing.copy(usage = null).inlineUsage(state.inlineUsage))
        assertNull(missing.lastRequestUsage())
        val next = TokenUsage(250, 40, cachedTokens = 0)
        commit(missing.copy(stepCount = 34, lastUsage = next))
        assertEquals(InlineUsage(34, next, 60f), state.inlineUsage)
        assertEquals(InlineUsage(35, next, 80f), measured.copy(
            stepCount = 35, lastUsage = next, usage = TokenUsage(4000, 160),
        ).inlineUsage(state.inlineUsage))
    }

    @Test
    fun `inline measurements do not cross branches or survive removal or rollback`() {
        val page = ChatUiInteractionState()
        val usage = TokenUsage(100, 20)
        val a = UIMessage.assistant("one").copy(stepCount = 3, usage = usage, lastUsage = usage)
        val b = UIMessage.assistant("two").copy(stepCount = 3, usage = usage.copy(partial = true))
        val node = MessageNode(messages = listOf(a, b))
        page.retain(listOf(node), previewId = a.id)
        page.retain(listOf(node.copy(selectIndex = 1)), previewId = b.id)
        val snapshot = page.message(a.id).inlineUsage
        assertEquals(usage, snapshot?.lastUsage)
        assertNull(page.message(b.id).inlineUsage)
        assertNull(a.copy(stepCount = 2, lastUsage = null).inlineUsage(snapshot))
        val first = ExecutionSegment(0, 1, ProviderSetting.Claude().executionSource(Model(modelId = "a")))
        val second = ExecutionSegment(1, 2, ProviderSetting.Google().executionSource(Model(modelId = "b")))
        val measured = a.copy(executionSegments = listOf(first))
        val moved = measured.copy(parts = a.parts + UIMessagePart.Text("two"), outputStart = 1,
            executionSegments = listOf(first, second), stepCount = 4, lastUsage = null)
        assertNull(moved.inlineUsage(measured.inlineUsage(null)))
        page.retain(listOf(MessageNode.of(b)))
        assertNull(page.message(a.id).inlineUsage)
    }

    @Test
    fun `offscreen drafts and toggles survive branch selection without sharing call ids`() {
        val page = ChatUiInteractionState()
        val a = UIMessage.assistant("one")
        val b = UIMessage.assistant("two")
        val node = MessageNode(messages = listOf(a, b))
        val first = page.message(a.id)
        first.group(0).expanded = true
        first.notice(2).expanded = true
        val tool = first.tool(1, "shared")
        tool.answers["q"] = "draft"
        tool.multiAnswers["m"] = setOf("a", "b")
        tool.showResult = true
        tool.expanded = true
        page.retain(listOf(node.copy(selectIndex = 1)))
        assertTrue(page.message(b.id).tool(1, "shared").answers.isEmpty())
        assertFalse(page.message(b.id).group(0).expanded)
        assertFalse(first.group(1).expanded)
        assertFalse(first.tool(1, "other").showResult)
        page.retain(listOf(node))
        val returned = page.message(a.id)
        assertSame(tool, returned.tool(1, "shared"))
        assertEquals("draft", returned.tool(1, "shared").answers["q"])
        assertEquals(setOf("a", "b"), returned.tool(1, "shared").multiAnswers["m"])
        assertTrue(returned.group(0).expanded && returned.notice(2).expanded)
        assertTrue(returned.tool(1, "shared").showResult && returned.tool(1, "shared").expanded == true)
        page.retain(listOf(MessageNode.of(b)))
        assertNotSame(first, page.message(a.id))
        assertTrue(page.message(a.id).tool(1, "shared").answers.isEmpty())
        assertTrue(ChatUiInteractionState().message(a.id).tool(1, "shared").answers.isEmpty())
    }

    @Test
    fun `auto close applies at completion but never on remount of finished reasoning`() {
        val message = ChatUiInteractionState.Message()
        val created = Instant.fromEpochMilliseconds(42)
        val thought = message.reasoning(1, created)
        thought.update(loading = true, preview = true, autoClose = true)
        assertEquals(ReasoningCardState.Preview, thought.mode)
        thought.update(loading = false, preview = true, autoClose = true)
        assertEquals(ReasoningCardState.Collapsed, thought.mode)
        thought.mode = ReasoningCardState.Expanded
        message.reasoning(1, created).update(loading = false, preview = true, autoClose = true)
        assertEquals(ReasoningCardState.Expanded, thought.mode)
        assertNotSame(thought, message.reasoning(2, created))
    }

    @Test
    fun `prefetch and clipped controls do not report exposure and disposal cancels the wait`() = runBlocking {
        val row = mutableStateOf(false)
        val controls = mutableStateOf(false)
        val shown = mutableListOf<String>()
        val exposure = DebugCardExposure({ row.value }) { shown.add(it) }
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            exposure.reportWhenVisible("ask") { controls.value }
        }
        val discarded = launch(start = CoroutineStart.UNDISPATCHED) {
            exposure.reportWhenVisible("discarded") { controls.value }
        }
        discarded.cancelAndJoin()
        Snapshot.withMutableSnapshot { controls.value = true }
        yield()
        assertTrue(shown.isEmpty())
        Snapshot.withMutableSnapshot { controls.value = false; row.value = true }
        yield()
        assertTrue(shown.isEmpty())
        Snapshot.withMutableSnapshot { controls.value = true }
        withTimeout(2000) { job.join() }
        assertEquals(listOf("ask"), shown)
    }

    @Test
    fun `reused or missing call id cannot inherit a prior step of the same message`() {
        for (id in listOf("reused", "")) {
            val state = ChatUiInteractionState.Message()
            val completed = state.tool(2, id)
            completed.answers["q"] = "old answer"
            completed.multiAnswers["q"] = setOf("old")
            completed.expanded = false
            completed.showResult = true
            val pending = state.tool(6, id)
            assertTrue(pending.answers.isEmpty() && pending.multiAnswers.isEmpty())
            assertTrue(pending.expanded == null && !pending.showResult)
            pending.answers["q"] = "new draft"
            assertSame(pending, state.tool(6, id))
            assertEquals("old answer", state.tool(2, id).answers["q"])
            assertNotSame(pending, state.tool(6, "new-id"))
        }
    }
}
