package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.ClientCompatProfile
import me.rerere.ai.provider.ClientCompatRegistry
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.compressionMessages
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.ai.replayParams
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.manualPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeHistoryMeterTest {
    private val plain = ContextBaselineWorkloads.defaultClaudeProvider().copy(clientCompat = ClientCompatProfile.NONE)
    private val compat = plain.copy(clientCompat = ClientCompatProfile.CLAUDE_CODE)
    private val model = plain.models.single()
    private val history = List(250) { listOf(UIMessage.user("a"), UIMessage.assistant("b")) }.flatten()
    private val meter = AppRequestMeter

    @Test
    fun `removing history saves only the history even with Claude Code request overhead`() = runTest {
        val params = TextGenerationParams(model, sessionId = "meter-session")
        val system = UIMessage.system("keep this prompt")
        val question = UIMessage.user("next")
        val preamble = ClientCompatRegistry.CLAUDE_CODE_SYSTEM_PROMPT
        val userId = ClientCompatRegistry.claudeCodeMetadataUserId(compat.id, params.sessionId)
        val fixedBytes = preamble.toByteArray().size + """"metadata":{"user_id":"$userId"},""".toByteArray().size
        for (route in listOf(plain, compat)) {
            suspend fun full(messages: List<UIMessage>) = meter.measureStep(StepRequest(messages, params), route).budget
            val before = full(listOf(system) + history + question)
            val retained = full(listOf(system, question))
            val historyTokens = before.inputTokens - retained.inputTokens
            val historyBytes = before.bodyBytes - retained.bodyBytes
            assertEquals(3500, historyTokens)
            assertEquals(500 * 33L, historyBytes)
            val replay = meter.replayTarget(route, params)
            val cuts = history.map { checkNotNull(meter.measureSlice(listOf(it), replay, null, false, true)) }
            assertEquals(historyTokens.toLong(), cuts.sumOf { it.tokens })
            assertEquals(historyBytes, cuts.sumOf { it.bytes })
            assertEquals(SliceMeasurement(1, 1), meter.measureSlice(history.take(1), replay, null, true, true))
            assertEquals(historyTokens, meter.historyTokens(history, route, params))
            // Idle UI bytes exclude message envelopes as well as the request-wide metadata.
            assertEquals(500L, meter.estimateHistoryBytes(history, route, params).bytes)
            assertEquals(0, meter.historyTokens(emptyList(), route, params))
            assertEquals(0L, meter.estimateHistoryBytes(emptyList(), route, params).bytes)
            assertEquals(null, meter.measureSlice(emptyList(), replay, null, false, true))
            if (route == compat) {
                val ordinary = meter.measureStep(StepRequest(listOf(system, question), params), plain).budget
                assertEquals(estimateText(preamble), (retained.inputTokens - ordinary.inputTokens).toLong())
                assertEquals(fixedBytes.toLong(), retained.bodyBytes - ordinary.bodyBytes)
                val standalone = full(listOf(question))
                val bare = meter.measureStep(StepRequest(listOf(question), params), plain).budget
                assertEquals(estimateText(preamble) + 6, (standalone.inputTokens - bare.inputTokens).toLong())
                assertEquals(fixedBytes + 32L, standalone.bodyBytes - bare.bodyBytes)
            }
        }
    }

    @Test
    fun `SMART does not propose a paid handoff for fixed overhead but an explicit summary pays it once`() = runTest {
        val assistant = Assistant(name = "Fixture", chatModelId = model.id)
        val messages = history + UIMessage.user("next?")
        val settings = Settings(assistantId = assistant.id, assistants = listOf(assistant), chatModelId = model.id,
            providers = listOf(plain))
        val chat = Conversation(assistantId = assistant.id, messageNodes = messages.map { it.toMessageNode() }).bindConfig(settings)
        val smart = MaintenanceOptions(intent = MaintenanceIntent.SMART, scope = MaintenanceScope.ALL,
            goal = MaintenanceGoal.MAX, keepTurns = 0)
        for (route in listOf(plain, compat)) {
            val target = checkNotNull(settings.copy(providers = listOf(route)).localTarget(chat))
            val (autoPlan, preview) = chat.manualPlan(target, smart, MaintenanceOrigin.USER, meter = AppRequestMeter)
            assertFalse("${route.clientCompat}: before=${preview.before} gain=${preview.estimatedNetTokens}", preview.requiresModel)
            assertEquals(null, autoPlan.handoff)
            assertEquals(3508, preview.before) // 500 short messages + the retained question
            assertEquals(0L, preview.estimatedNetTokens)

            val (explicit, paid) = chat.manualPlan(target, smart.copy(intent = MaintenanceIntent.HANDOFF), MaintenanceOrigin.USER, meter = AppRequestMeter)
            val cut = checkNotNull(explicit.handoff)
            assertEquals(3500, cut.estimatedTokens)
            assertEquals(500, cut.slices.size)
            val input = compressionMessages(cut.projection.render(), buildCompressPrompt(cut.instructions, targetTokens = cut.projection.summaryTarget))
            val params = checkNotNull(target.replayParams(chat))
            val summary = meter.prepareCompressionStep(input, params, route)
            assertEquals(summary.budget.inputTokens, paid.summaryInput)
            assertEquals(MeasurementScope.TOOLLESS_SUMMARY, summary.budget.scope)
            if (route == compat) {
                val normal = meter.prepareCompressionStep(input, params, plain)
                val prompt = ClientCompatRegistry.CLAUDE_CODE_SYSTEM_PROMPT
                assertEquals(estimateText(prompt), (summary.budget.inputTokens - normal.budget.inputTokens).toLong())
                assertTrue(summary.budget.bodyBytes - normal.budget.bodyBytes > prompt.length)
                val wire = ContextBaselineWorkloads.captureWireBody(route, summary.step)
                assertEquals(1, wire.split(prompt).size - 1)
                val userId = ClientCompatRegistry.claudeCodeMetadataUserId(route.id, params.sessionId)
                assertEquals(1, wire.split(userId).size - 1)
            }
        }
    }
}
