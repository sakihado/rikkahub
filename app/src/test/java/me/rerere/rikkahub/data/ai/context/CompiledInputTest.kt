package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.HistoryTrimMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.service.debugShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompiledInputTest {
    private val provider = ProviderSetting.OpenAI(apiKey = "never-expose", useResponseApi = true)
    private val model = Model(modelId = "offline", abilities = listOf(ModelAbility.TOOL))
    private val params = TextGenerationParams(model)
    private suspend fun compile(messages: List<UIMessage>, config: TextGenerationParams = params) =
        StepRequest(messages.requestHistory(), config).measure(provider, trackPrefix = true, meter = AppRequestMeter)

    @Test fun `note moves without losing calibration but common prefix ends before it`() = runTest {
        val head = UIMessage.user("original ".repeat(10_000))
        val note = UIMessage.user("").copy(isSynthetic = true,
            parts = listOf(UIMessagePart.Text("private notes").from(ProjectedText.MOVING_NOTE)))
        val old = compile(listOf(head, note)).budget
        val next = listOf(head, UIMessage.assistant("continued"), note)
        val moved = compile(next).budget
        val usage = TokenUsage(24_000, 50, cachedTokens = 22_500)
        val anchor = old.observation(usage)
        assertEquals(24_000, moved.forChat(null, anchor).reportedBase)
        val edited = compile(next.dropLast(1) + note.copy(parts = listOf(
            UIMessagePart.Text("changed").from(ProjectedText.MOVING_NOTE)))).budget
        assertNull(edited.forChat(null, anchor).reportedBase)
        val before = checkNotNull(old.prefix)
        for (item in listOf(moved, edited)) {
            assertEquals(22_500, before.commonTokens(checkNotNull(item.prefix)))
        }
        val tool = Tool("lookup", "search") { error("comparison executed a tool") }
        val changedTools = compile(next, params.copy(tools = listOf(tool))).budget
        assertEquals(0, before.commonTokens(changedTools.prefix!!))
        val other = compile(next, params.copy(model = model.copy(modelId = "other"))).budget
        assertNull(before.commonTokens(other.prefix!!))
        val summary = head.copy(parts = listOf(UIMessagePart.Text("stage").from(ProjectedText.SUMMARY)))
        val compact = compile(listOf(summary, note))
        assertEquals(0, before.commonTokens(compact.budget.prefix!!))
        val window = MainInputWindow()
        val scope = SampleScope("sensitive-route", listOf(head.id), emptySet(), InputPreference(272_000))
        window.complete(scope, null, old, window.compare(scope, old, old, null, 0), usage, true, 1L)
        val comparison = window.compare(scope, edited, compact.budget, null, 2L)
        assertEquals(22_500, comparison.additionalRewrite)
        assertEquals(edited.bodyBytes - compact.budget.bodyBytes, comparison.savedBytes)
        val shape = compact.step.debugShape("turn", compact.budget.copy(comparison = comparison)).toString()
        assertTrue("inputComparison" in shape && "estimatedHits" in shape && "additionalRewrite" in shape)
        assertTrue(listOf("never-expose", "private notes", "sensitive-route", before.protocol).none { it in shape })
    }

    @Test fun `requested cache lifetime is diagnostic even without a price quote`() = runTest {
        val scope = SampleScope("fixed", emptyList(), emptySet(), null)
        val request = StepRequest(listOf(UIMessage.user("x".repeat(8000))), params)
        for (ttl in ClaudePromptCacheTtl.entries) {
            val route = ProviderSetting.Claude(promptCaching = true, promptCacheTtl = ttl)
            val budget = request.measure(route, trackPrefix = true, meter = AppRequestMeter).budget
            val window = MainInputWindow()
            window.complete(scope, null, budget, window.compare(scope, budget, budget, null, 0),
                TokenUsage(2200, 1, 1800), true, 0)
            val later = window.compare(scope, budget, budget, null, 310_000).baseline
            assertEquals(ttl == ClaudePromptCacheTtl.FIVE_MINUTES, later.reuse.expired)
            assertEquals(1800, later.reuse.estimate)
            assertNull(later.inputCost)
        }
    }

    @Test fun `downgrade keeps argument and result costs and referencing the result does not erase arguments`() = runTest {
        val noTools = params.copy(model = model.copy(abilities = emptyList()))
        val script = """{"script":"${"m".repeat(8000)}"}"""
        val output = "return ".repeat(2000)
        val tool = UIMessagePart.Tool("one", "workspace_shell", script, output = listOf(UIMessagePart.Text(output)))
        val message = UIMessage.assistant("").copy(parts = listOf(tool))
        val full = compile(listOf(message), noTools)
        val reduced = compile(listOf(message.copy(parts = listOf(tool.copy(
            metadata = HistoryTrimMetadata(true, output.length.toLong()).toMetadata())))), noTools)
        val raw = checkNotNull(full.budget.costs)
        val short = checkNotNull(reduced.budget.costs)
        assertEquals(estimateText(script), raw.toolInput)
        assertEquals(raw.toolInput, short.toolInput)
        assertEquals(estimateText(output), raw.toolOutput)
        assertEquals(0L, short.toolOutput)
        assertTrue(short.references > 0 && short.toolEnvelope > 0)
        assertEquals(0L, short.body)
        assertTrue(full.budget.bodyBytes > reduced.budget.bodyBytes)
        val text = reduced.step.messages.single().parts.single() as UIMessagePart.Text
        assertEquals(text.copy(toolText = null).version(), text.version())
        assertEquals(estimateText(text.text), short.toolInput + short.references + short.toolEnvelope)
        assertEquals(0L, compile(listOf(UIMessage.user(text.text))).budget.costs!!.toolInput)
    }
}
