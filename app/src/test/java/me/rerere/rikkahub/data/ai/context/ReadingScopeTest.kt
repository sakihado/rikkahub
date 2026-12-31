package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.context.ContextBaselineWorkloads as C01
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.minutes

class ReadingScopeTest : LocalStrategyReplay() {
    private val state = ConversationContext(policy = ConversationContextPolicy(enabled = true, triggerTokens = 272000,
        keepRecentAgentSteps = 0, targetPercent = 75, allowHandoff = false))
    private val reads = (1..160).map { i ->
        C01.readFileCall("file-$i", i, "/workspace/src/module$i.kt", C01.asciiBlock("evidence-$i", 1950))
    }
    private fun question(verb: String) = C01.userMessage(1, "constraints: metric=ok\n${verb}模块 1 和 2，再独立检查剩余模块")

    @Test fun pressure() = runTest(timeout = 6.minutes) {
        val start = C01.assistantMessage(2, emptyList(), stepCount = 0, stopReason = AssistantStopReason.RUNNING)
        val task = C01.LongLoopWorkload("reading", listOf(question("对比"), start), state, reads)
        val steps = simulate(task, "C06", 0, WorkloadPolicy, cap = 500000)
        val firstEdit = steps.firstOrNull { it.removed.isNotEmpty() }
        println("scope last=${steps.last().input} first=${firstEdit?.decision()}")
        assertNotNull(firstEdit)
        assertTrue("Expected final step below preference 272K, got ${steps.last().input}", steps.last().input < 272000)
        // Compared targets (module 1 & 2) remain protected throughout the 160-step run.
        assertTrue(steps.none { "file-1" in it.removed || "file-2" in it.removed })
    }

    @Test fun scope() = runTest {
        val model = C01.defaultModel(providerInputLimit = 500000)
        val provider = C01.defaultResponsesProvider().copy(models = listOf(model))
        val params = TextGenerationParams(model, tools = C01.baselineTools())
        val reply = C01.assistantMessage(2, reads.take(150), stepCount = 150)
        for (verb in listOf("检查", "对比", "通读", "跨轮")) {
            val messages = if (verb == "跨轮") listOf(question("对比"), reply, C01.userMessage(3, "比较两个方案的费用"))
                else listOf(question(verb), reply)
            val h = originalWorkload(messages, state)
            val max = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL, goal = MaintenanceGoal.MAX)
            val plan = h.planMaintenance(MaintenanceOrigin.USER, max.intent, provider, model = model,
                options = max, params = params, meter = AppRequestMeter)
            assertTrue(max.protectActive)
            assertEquals(150, h.facts.timeline.size)
            val active = h.units.filter { plan.window.material(it) == MaterialUse.ACTIVE }
            val activeIds = active.map { (it.part as UIMessagePart.Tool).toolCallId }.toSet()
            println("scope $verb batches=${h.facts.timeline.size} active=${active.size} targets=${plan.targets.size} historyBytes=${plan.stats.activeBytes}")
            when (verb) {
                "检查", "跨轮" -> {
                    assertEquals(setOf("file-148", "file-149", "file-150"), activeIds)
                    assertEquals(147, plan.targets.size)
                }
                "对比", "通读" -> {
                    assertEquals(setOf("file-1", "file-2", "file-148", "file-149", "file-150"), activeIds)
                    assertEquals(145, plan.targets.size)
                }
            }
            val selected = plan.targets.map { it.messageId to it.partIndex }.toSet()
            val manager = ContextManager(provider, meter = AppRequestMeter) { _, _ -> error("no handoff") }
            val adopted = manager.applyManual(plan, System.nanoTime())
            assertEquals(selected, adopted.state.trimmed.map { it.messageId to it.partIndex }.toSet())
            val next = manager.prepare(adopted, { throw it }) {
                StepRequest(it.render().requestHistory(), params).measure(provider, meter = AppRequestMeter)
            }
            val wire = C01.captureWireBody(provider, next.request)
            val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(folder.root), C01.fixedUuid(9)) { adopted.modelBranch }
            for (unit in h.units) {
                val tool = unit.part as? UIMessagePart.Tool ?: continue
                val i = tool.toolCallId.substringAfter('-')
                assertEquals("evidence-$i presence mismatch for $verb", unit.key !in selected, "evidence-$i: metric=ok" in wire)
                if (unit.key in selected) {
                    val ref = h.byId.getValue(unit.messageId).historyRef(unit.index)
                    assertTrue(ref in wire)
                    if (i == "3") assertTrue((tool.output.single() as UIMessagePart.Text).text in reader.read(ref, limit = 16000).content)
                }
            }
            if (verb == "对比" || verb == "通读") {
                assertTrue("evidence-1: metric=ok" in wire && "evidence-2: metric=ok" in wire)
                assertFalse("evidence-3: metric=ok" in wire)
            } else {
                assertFalse("evidence-1: metric=ok" in wire || "evidence-2: metric=ok" in wire)
            }
            println("scope $verb sent=${next.budget.localTokens}")
        }
    }
}
