package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.collectTextGeneration
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.ai.context.ContextAction
import me.rerere.rikkahub.data.ai.context.ContextCommand
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.summarySource
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ConversationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import kotlin.uuid.Uuid

class CompressionSummaryTest {
    @Test
    fun `handoff prompt distinguishes user authority and work states while keeping custom focus`() {
        val prompt = buildCompressPrompt("保留文件名", "Chinese")
        assertTrue(prompt.contains("end of the supplied history"))
        assertTrue(prompt.contains("rejected options") && prompt.contains("deferred work"))
        assertTrue(prompt.contains("unapproved assistant proposals"))
        assertTrue(prompt.contains("running, failed, planned and unverified"))
        assertTrue(prompt.endsWith("保留文件名"))
    }

    @Test
    fun `short and long previews use chat transport without injecting an OpenAI output cap`() = runTest {
        val assistant = Assistant(customBodies = listOf(
            CustomBody("stream", JsonPrimitive(false)),
            CustomBody("max_output_tokens", JsonPrimitive(4096)),
        ))
        val model = Model(
            contextLength = 32_768,
            tools = setOf(BuiltInTools.Search),
            customBodies = listOf(CustomBody("max_tokens", JsonPrimitive(512)), CustomBody("stream_options", JsonPrimitive(false))),
        )
        val provider = object : Provider<ProviderSetting.OpenAI> {
            override suspend fun listModels(providerSetting: ProviderSetting.OpenAI) = listOf(model)

            override suspend fun generateText(
                providerSetting: ProviderSetting.OpenAI,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ) = TextGenerationResult("id", model.modelId, UIMessage.assistant("non-stream"))

            override suspend fun streamText(
                providerSetting: ProviderSetting.OpenAI,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ) = flowOf(
                StreamChunk.TextStart("a"), StreamChunk.TextDelta("a", "摘"), StreamChunk.TextDelta("a", "要"),
                StreamChunk.Usage(TokenUsage(completionTokens = 2)), StreamChunk.Finish("stop"),
            )
        }
        for (size in listOf(10, 8418)) {
            val target = UIMessage.assistant("文".repeat(size))
            val history = ContextHistory(listOf(UIMessage.user("neighbor"), target), ConversationContext())
            val version = requireNotNull(history.statusFor(target.id)).version
            val (source, prompt) = history.summarySource(ContextCommand(target.id, version, ContextAction.PREVIEW))
            for (responses in listOf(true, false)) {
                val setting = ProviderSetting.OpenAI(useResponseApi = responses)
                val request = AppRequestMeter.prepareCompressionStep(source + UIMessage.user(prompt), TextGenerationParams(model, customBody = assistant.customBodies + model.customBodies), setting)
                request.budget.requireFits()
                assertEquals(32_768 - 4096, request.budget.inputLimit)
                val params = request.step.params
                assertNull(params.maxTokens)
                assertTrue(params.tools.isEmpty() && params.model.tools.isEmpty())
                assertTrue(params.customBody.isEmpty())
                assertEquals(ReasoningLevel.AUTO, params.reasoningLevel)
                val result = provider.generateCompression(setting, request.step, assistant.streamOutput)
                assertEquals("摘要", result.message.compressionSummaryOrNull())
                assertEquals("stop", result.finishReason)
                assertEquals(2, result.usage?.completionTokens)
                val plain = provider.generateCompression(setting, request.step, streamOutput = false)
                assertEquals("non-stream", plain.message.toText())
            }
        }
    }

    @Test
    fun `small windows still reserve one quarter and explicit or required caps stay bounded`() = runTest {
        suspend fun prepare(provider: ProviderSetting, limit: Int?) = AppRequestMeter.prepareCompressionStep(
            listOf(UIMessage.user("x")), TextGenerationParams(Model(contextLength = 2048), maxTokens = limit), provider,
        )
        val openAI = ProviderSetting.OpenAI()
        assertEquals(1536, prepare(openAI, null).budget.inputLimit)
        assertEquals(256, prepare(openAI, 256).step.params.maxTokens)
        assertEquals(512, prepare(openAI, 8192).step.params.maxTokens)
        assertEquals(512, prepare(ProviderSetting.Claude(), null).step.params.maxTokens)
    }

    @Test
    fun `streamed previews reject missing or incomplete protocol ends and preserve truncation reasons`() = runTest {
        val start = StreamChunk.TextStart("a")
        val delta = StreamChunk.TextDelta("a", "partial")
        val model = Model()
        val closed = StreamChunk.Finish(protocolCompleted = false)
        for (chunks in listOf(flowOf(start, delta), flowOf(start, delta, closed))) {
            assertTrue(runCatching { chunks.collectTextGeneration(model) }.exceptionOrNull() is EOFException)
        }
        val truncated = flowOf(start, delta, StreamChunk.Finish("incomplete:max_output_tokens")).collectTextGeneration(model)
        assertTrue(isIncompleteHandoff(truncated.finishReason))
    }

    private fun reply(vararg parts: UIMessagePart) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = parts.toList(),
    )

    @Test
    fun `never accept partial summaries from providers`() {
        listOf("length", "MAX_TOKENS", "max_output_tokens", "incomplete: limit", "cancelled", "pause_turn",
            "continuation", "requires_continuation", "refusal", "content_filter", "safety", "tool_use",
            "requires_action", "tool_calls", "failed", "in_progress").forEach {
            assertTrue(isIncompleteHandoff(it))
        }
        assertFalse(isIncompleteHandoff("stop"))
        assertFalse(isIncompleteHandoff(null))
        assertFalse(isIncompleteHandoff("end_turn"))
        assertFalse(isIncompleteHandoff("stop_sequence"))
    }

    @Test
    fun `plain text reply is the summary`() {
        val summary = reply(UIMessagePart.Text("  [Summary of previous conversation]\n## User Goals\n...  "))
            .compressionSummaryOrNull()

        assertEquals("[Summary of previous conversation]\n## User Goals\n...", summary)
    }

    @Test
    fun `reply with a tool call is rejected even if it has text`() {
        val summary = reply(
            UIMessagePart.Text("Let me check the file first."),
            UIMessagePart.Tool(toolCallId = "call_1", toolName = "workspace_shell", input = "{}"),
        ).compressionSummaryOrNull()

        assertNull(summary)
    }

    @Test
    fun `inline think tags are stripped`() {
        val summary = reply(UIMessagePart.Text("<think>planning the summary</think>\n[Summary of previous conversation]"))
            .compressionSummaryOrNull()

        assertEquals("[Summary of previous conversation]", summary)
    }

    @Test
    fun `reasoning parts are not part of the summary`() {
        val summary = reply(
            UIMessagePart.Reasoning(reasoning = "planning the summary"),
            UIMessagePart.Text("[Summary of previous conversation]"),
        ).compressionSummaryOrNull()

        assertEquals("[Summary of previous conversation]", summary)
    }

    @Test
    fun `reply without text is rejected`() {
        assertNull(reply().compressionSummaryOrNull())
    }
}
