package me.rerere.rikkahub

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.AttachmentBudgetMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.ReplayTarget
import me.rerere.ai.util.RequestFiles
import me.rerere.rikkahub.data.ai.context.ContextStateException
import me.rerere.rikkahub.data.ai.context.MeasurementScope
import me.rerere.rikkahub.data.ai.context.RequestMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure `:core:runtime` measurement tests (no `:app`, no `:ai`, no Android).
 * Verifies the replaceable [RequestMeter] contract across compiled chat steps, toolless summaries,
 * idle history estimates, attachment listing, trim inspection, and media-revision prefix tracking.
 */
class RequestMeterTest {
    private val model = Model(
        modelId = "runtime-test-model",
        contextLength = 32_000,
        contextLengthExplicit = true,
        requestSizeLimitMb = 4,
        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        abilities = listOf(ModelAbility.TOOL),
        tools = setOf(BuiltInTools.Search),
    )

    private fun testMeter(
        fileLengths: Map<String, Long> = emptyMap(),
        imageSizes: Map<String, Long> = emptyMap(),
        revisions: MutableMap<String, String> = mutableMapOf(),
    ): RequestMeter {
        val files = object : RequestFiles {
            override fun length(url: String): Long = fileLengths[url] ?: 0L
            override fun imageBase64Bytes(url: String, exact: Boolean, passthroughLossless: Boolean): Long? =
                imageSizes[url]
            override fun mediaRevision(url: String): String? = revisions[url]
        }
        return RequestMeter.create(
            resolveReplay = { provider, params ->
                ReplayTarget(
                    provider = provider,
                    params = params,
                    googleOrigin = { "google:${it.id}:test" },
                    generationOverrides = { JsonObject(emptyMap()) },
                    nativeServer = { _, _, _ -> false },
                    chatReasoningIndices = { emptySet() },
                    openRouterDetails = { false },
                )
            },
            files = files,
        )
    }

    @Test
    fun `providerless meter rejects concrete providers instead of silently dropping protocol rules`() = runTest {
        val provider = ProviderSetting.OpenAI(apiKey = "test")
        val step = StepRequest(listOf(UIMessage.user("hello")), TextGenerationParams(model))
        val failure = runCatching {
            RequestMeter.PROVIDERLESS.measureStep(step, provider)
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)

        // With provider == null, PROVIDERLESS works for pure history/step estimates.
        val ok = RequestMeter.PROVIDERLESS.measureStep(step, provider = null)
        assertEquals(MeasurementScope.COMPILED_REQUEST, ok.budget.scope)
        assertTrue(ok.budget.inputTokens > 0)
    }

    @Test
    fun `compiled chat step, toolless summary, and idle history keep distinct scopes and parameters`() = runTest {
        val provider = ProviderSetting.Claude(apiKey = "test")
        val meter = testMeter()
        val tool = Tool("workspace_read_file", "Read a file from the workspace") { error("never executed") }
        val chatParams = TextGenerationParams(
            model = model,
            tools = listOf(tool),
            builtInTools = setOf(BuiltInTools.Search),
            maxTokens = 8_000,
            reasoningLevel = ReasoningLevel.HIGH,
            customBody = listOf(
                CustomBody("tools", JsonPrimitive("forbidden")),
                CustomBody("top_k", JsonPrimitive(40)),
            ),
        )
        val history = listOf(UIMessage.user("Summarize the investigation findings."))

        val chat = meter.measureStep(StepRequest(history, chatParams), provider, trackPrefix = true)
        val summary = meter.prepareCompressionStep(history, chatParams, provider, strictInputTokens = 10_000)
        val idleTokens = meter.historyTokens(history, provider, chatParams)

        assertEquals(MeasurementScope.COMPILED_REQUEST, chat.budget.scope)
        assertEquals(MeasurementScope.TOOLLESS_SUMMARY, summary.budget.scope)
        assertTrue(checkNotNull(chat.budget.costs).toolDefinitions > 0L)
        assertEquals(0L, checkNotNull(summary.budget.costs).toolDefinitions)
        assertTrue(summary.step.params.tools.isEmpty())
        assertTrue(summary.step.params.builtInTools.isEmpty())
        assertTrue(summary.step.params.model.tools.isEmpty())
        assertEquals(ReasoningLevel.AUTO, summary.step.params.reasoningLevel)
        assertEquals(listOf("top_k"), summary.step.params.customBody.map { it.key })
        assertEquals(4096, summary.budget.capacity?.outputReserve)
        assertEquals(10_000, summary.budget.inputLimit)
        assertTrue(idleTokens < chat.budget.inputTokens)
    }

    @Test
    fun `replaceable RequestFiles drives attachment sizing and media revision prefix invalidation`() = runTest {
        val url = "file:///virtual/photo.png"
        val revisions = mutableMapOf(url to "rev-1")
        val meter = testMeter(
            fileLengths = mapOf(url to 12_000L),
            imageSizes = mapOf(url to 16_000L),
            revisions = revisions,
        )
        val provider = ProviderSetting.OpenAI(apiKey = "test", useResponseApi = true)
        val image = UIMessagePart.Image(url)
        val msg = UIMessage.user("inspect image").copy(parts = listOf(UIMessagePart.Text("inspect image"), image))
        val params = TextGenerationParams(model)

        val first = meter.measureStep(StepRequest(listOf(msg), params), provider, trackPrefix = true)
        assertNotNull(first.budget.prefix)
        assertTrue(first.budget.bodyBytes >= 16_000L)

        // Changing only the media revision invalidates the input prefix without touching message text.
        first.budget.requireDispatch(meter.files, null)
        revisions[url] = "rev-2"
        val stale = runCatching { first.budget.requireDispatch(meter.files, null) }.exceptionOrNull()
        assertEquals("STALE_INPUT_MEDIA", (stale as ContextStateException).errorCode)
        val updated = meter.measureStep(StepRequest(listOf(msg), params), provider, trackPrefix = true)
        assertNotNull(updated.budget.prefix)
        assertNotEquals(first.budget.prefix, updated.budget.prefix)

        // Missing revision makes local file uncertifiable for prefix calibration.
        revisions.remove(url)
        val uncertifiable = meter.measureStep(StepRequest(listOf(msg), params), provider, trackPrefix = true)
        assertNull(uncertifiable.budget.prefix)

        // Idle attachment listing and byte estimate use the exact same replaceable RequestFiles.
        val listed = meter.listAttachments(listOf(msg), provider)
        assertEquals(1, listed.size)
        assertEquals(16_000L, listed.single().bytes)

        val omittedMsg = msg.copy(parts = listOf(
            UIMessagePart.Text("inspect image"),
            image.copy(metadata = AttachmentBudgetMetadata(omitted = true).toMetadata()),
        ))
        val afterOmit = meter.estimateHistoryBytes(listOf(omittedMsg), provider, params)
        val beforeOmit = meter.estimateHistoryBytes(listOf(msg), provider, params)
        assertTrue(beforeOmit.bytes - afterOmit.bytes >= 15_000L)
    }
}
