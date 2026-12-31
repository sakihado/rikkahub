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
import me.rerere.rikkahub.data.model.WorkChange
import me.rerere.rikkahub.data.model.WorkPatch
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

    private fun sample(step: Int, name: String, prefix: String = "") = C01.readFileCall(
        "sample-$step", step, "/workspace/src/$name.kt", prefix + "sample-$step: metric=ok\n" + C01.asciiBlock("body", 1500),
    )

    private fun history(question: String, files: List<UIMessagePart.Tool>, previous: Int = 0): ContextHistory {
        val messages = buildList {
            if (previous > 0) {
                add(C01.userMessage(1, "检查项目"))
                add(C01.assistantMessage(2, files.take(previous), stepCount = previous))
            }
            add(C01.userMessage(3, question))
            if (previous < files.size) {
                val current = files.drop(previous).map { it.copy(stepIndex = checkNotNull(it.stepIndex) - previous) }
                add(C01.assistantMessage(4, current, stepCount = current.last().stepIndex))
            }
        }
        return originalWorkload(messages, state.copy(policy = state.policy.copy(triggerTokens = 5000)))
    }

    private val model = C01.defaultModel(providerInputLimit = 500000)
    private val provider = C01.defaultResponsesProvider().copy(models = listOf(model))
    private val params = TextGenerationParams(model, tools = C01.baselineTools())
    private val manager = ContextManager(provider, meter = AppRequestMeter) { _, _ -> error("no handoff") }
    private val compiler = C01.offlineCompiler(provider, model)

    private suspend fun prepare(history: ContextHistory) = manager.prepare(history, { throw it }) {
        compiler.compile(it, params, null).measure(provider, meter = AppRequestMeter)
    }

    private val max = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL, goal = MaintenanceGoal.MAX)
    private suspend fun maxPlan(h: ContextHistory) = h.planMaintenance(
        MaintenanceOrigin.USER, max.intent, provider, model = model, options = max, params = params, meter = AppRequestMeter,
    )

    // Exercise both entry points independently on the same committed originals. A preview or a
    // signal alone doesn't prove the provider received the old and new bodies (or their refs).
    private suspend fun checkWire(h: ContextHistory, expected: Set<Int>) {
        val question = h.questionText
        val plan = maxPlan(h)
        val adopted = manager.applyManual(plan, System.nanoTime())
        val manual = prepare(adopted)
        val auto = prepare(h)
        val tools = h.units.filter { it.part is UIMessagePart.Tool }
        val keep = expected + (tools.size - 2..tools.size)
        assertEquals(tools.map { it.batch }.distinct().size, h.facts.timeline.size)
        assertTrue(max.protectActive)
        assertEquals(plan.targets.map { it.messageId to it.partIndex }.toSet(),
            adopted.state.trimmed.map { it.messageId to it.partIndex }.toSet())
        val manualBody = C01.captureWireBody(provider, manual.request)
        val autoBody = C01.captureWireBody(provider, auto.request)
        fun present(wire: String) = (1..tools.size).filterTo(mutableSetOf()) { "sample-$it: metric=ok" in wire }
        val sent = present(manualBody)
        val automatic = present(autoBody)
        println("$question: active=${tools.count { plan.window.material(it) == MaterialUse.ACTIVE }} " +
            "targets=${plan.targets.size} manual=$sent auto=$automatic")
        assertEquals(question, keep, sent)
        assertEquals(tools.size - keep.size, plan.targets.size)
        assertEquals(question, keep, automatic)
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(folder.root), C01.fixedUuid(9)) { adopted.modelBranch }
        for ((i, unit) in tools.withIndex()) {
            if (i + 1 in keep) continue
            val ref = h.byId.getValue(unit.messageId).historyRef(unit.index)
            assertTrue(ref in manualBody && ref in autoBody)
            if (i < 4) {
                val body = ((unit.part as UIMessagePart.Tool).output.single() as UIMessagePart.Text).text
                assertTrue(body in reader.read(ref, limit = 16000).content)
            }
        }
    }

    @Test fun dependencyMentions() = runTest {
        val files = (1..150).map { sample(it, "module$it", "module=1\n") }
        val h = history("对比模块1和2", files)
        assertEquals(150, h.facts.timeline.size)
        checkWire(h, setOf(1, 2))
        val mixed = listOf("Module-1", "module_2", "r1", "r2", "module10", "module20", "tail")
            .mapIndexed { i, name -> sample(i + 1, name, "module=1\n") }
        checkWire(history("对比模块1和2，再检查 r1 和 r2", mixed), setOf(1, 2))
    }

    @Test fun unrelatedPreviousRevisions() = runTest {
        // Both revisions have exactly the same line range, irrespective of the ID length.
        val files = (1..150).map { sample(it, "module${(it - 1) % 75 + 1}") }
        val h = history("比较两个方案的费用", files, previous = 150)
        assertEquals(150, h.facts.timeline.size)
        assertEquals(75, h.units.count { UseSignal.SUPERSEDED in h.facts.fact(it).signals })
        checkWire(h, emptySet())
    }

    private val price = "/workspace/src/Price.kt"
    private val cost = "/workspace/src/Cost.kt"
    private val other = "/workspace/src/Other.kt"
    private val drafts = listOf("Price", "Price", "Cost", "Cost", "Other", "Other", "Tail1", "Tail2", "Tail3")
        .mapIndexed { i, name -> sample(i + 1, name) }

    @Test fun unrelatedProhibition() = runTest {
        for (separator in listOf("，", "", "\n")) {
            checkWire(history("请对比 $price 的新旧版本${separator}但不要修改文件", drafts), setOf(1, 2))
        }
    }

    @Test fun prohibitionBeforeComparisonUnderPressure() = runTest {
        val pair = (1..2).map { i -> C01.readFileCall("file-$i", i, price, C01.asciiBlock("evidence-$i", 1950)) }
        val files = pair + reads.drop(2).take(148)
        for (task in listOf("不要修改文件，但请对比 $price 的新旧版本", "不要修改文件但请对比 $price 的新旧版本",
            "请对比 $price 的新旧版本但不要修改文件")) {
            val h = originalWorkload(listOf(C01.userMessage(1, task), C01.assistantMessage(2, files, stepCount = 150)), state)
            assertEquals(150, h.facts.timeline.size)
            val plan = maxPlan(h)
            val manual = prepare(manager.applyManual(plan, System.nanoTime()))
            val auto = prepare(h)
            suspend fun retained(result: PreparedContext): List<Int> {
                val wire = C01.captureWireBody(provider, result.request)
                return (1..2).filter { "evidence-$it: metric=ok" in wire }
            }
            val sent = listOf(retained(manual), retained(auto))
            println("$task: before=${auto.baseline.localTokens} targets=${plan.targets.size} autoTrim=${auto.state.trimmed.size} sent=$sent")
            assertEquals(task, listOf(listOf(1, 2), listOf(1, 2)), sent)
            assertEquals(145, plan.targets.size)
            assertTrue(auto.baseline.localTokens > 300000 && auto.state.trimmed.isNotEmpty())
        }
    }

    @Test fun negationAppliesToTheActionNotTheVersionLabel() = runTest {
        checkWire(history("不再对比 $price 的新旧版本", drafts), emptySet())
        checkWire(history("不再对比 $price 的新旧版本但请对比 $cost 的新旧版本", drafts), setOf(3, 4))
        checkWire(history("请对比 $cost 的新旧版本但不再对比 $price 的新旧版本", drafts), setOf(3, 4))
        checkWire(history("不要修改 $other 但请对比 $price 的新旧版本", drafts), setOf(1, 2))
        checkWire(history("不要再对比 $price 的新旧版本", drafts), emptySet())
        checkWire(history("不需要对比 $price 的新旧版本", drafts), emptySet())
        checkWire(history("不再继续对比 $price 的新旧版本", drafts), emptySet())
        checkWire(history("不要修改文件但请通读 $price", drafts), setOf(1, 2))
        checkWire(history("不再对比 /workspace/diff.kt 和 $price 的新旧版本", drafts), emptySet())
    }

    @Test fun negatedObject() = runTest {
        checkWire(history("不要对比 $other，只对比 $price", drafts), setOf(1, 2))
        checkWire(history("请对比 $price 但不要对比 $cost", drafts), setOf(1, 2))
        checkWire(history("不要对比 $price 的新旧版本", drafts), emptySet())
        checkWire(history("请对比模块1和2，不要对比 r1 和 r2", (1..8).map { sample(it, "r$it") }), emptySet())
        checkWire(history("检查 /workspace/src/diff.kt", listOf(sample(1, "diff")) + drafts.drop(1)), emptySet())
    }

    @Test fun pathList() = runTest {
        checkWire(history("请对比 $price, $cost，不要对比 $other", drafts), setOf(1, 2, 3, 4))
    }

    @Test fun lineList() = runTest {
        checkWire(history("请对比以下文件：\n- $price\n- $cost\n不要对比 $other", drafts), setOf(1, 2, 3, 4))
    }

    @Test fun adjacentRevisionsNeedASpecificDemand() = runTest {
        val pair = drafts.take(2) + (3..8).map { sample(it, "other$it") }
        checkWire(history("请对比新旧稿", pair, previous = 1), setOf(1, 2))
        checkWire(history("比较两个方案的费用", pair, previous = pair.size), emptySet())
        checkWire(history("请对比新旧稿", drafts, previous = drafts.size), emptySet())
        checkWire(history("请对比 $price 的新旧版本", drafts, previous = drafts.size), setOf(1, 2))
    }

    @Test fun explicitActivationPinAndParallelSiblingSurviveWithoutHints() = runTest {
        val files = drafts.mapIndexed { i, tool -> tool.copy(stepIndex = i.coerceAtLeast(1)) }
        val h = history("比较两个方案的费用", files)
        val first = h.units.first { it.part is UIMessagePart.Tool }
        val ref = h.byId.getValue(first.messageId).historyRef(first.index)
        val count = h.branch.last().parts.size
        val activate = WorkChange(h.ids, count, checkNotNull(h.workSources.version(count)), WorkPatch(activate = ref))
        val active = h.copy(state = h.state.copy(work = listOf(activate)))
        val pin = active.units.single { (it.part as? UIMessagePart.Tool)?.toolCallId == "sample-3" }
        val version = checkNotNull(active.statusFor(pin.messageId)).version
        val locked = active.applyCommand(ContextCommand(pin.messageId, version, ContextAction.PIN_TOOL, pin.index), null)
        assertEquals(8, locked.facts.timeline.size)
        checkWire(locked, setOf(1, 2, 3))
        checkWire(locked.copy(original = locked.original + C01.userMessage(5, "不再对比 $price 和 $cost 的新旧版本")),
            setOf(1, 2, 3))
    }

    @Test fun laterNamedComparisonRestoresOnlyItsOwnAutomaticReferences() = runTest {
        val h = history("检查项目", drafts)
        val folded = prepare(h)
        assertEquals(6, folded.state.trimmed.size)
        val demand = h.copy(original = h.original + C01.userMessage(5, "请对比 $price 的新旧版本但不要修改文件"),
            state = folded.state.copy(policy = state.policy))
        val restored = prepare(demand)
        assertEquals("restored", restored.record?.result)
        val wire = C01.captureWireBody(provider, restored.request)
        for (i in 1..6) assertEquals(i <= 2, "sample-$i: metric=ok" in wire)
    }

    @Test fun negatedComparisonDoesNotRestoreAutomaticReferences() = runTest {
        val h = history("检查项目", drafts)
        val folded = prepare(h)
        assertEquals(6, folded.state.trimmed.size)
        val plan = maxPlan(h)
        val manual = manager.applyManual(plan, System.nanoTime()).state
        assertEquals(6, manual.trimmed.count { it.manual })
        suspend fun checkNext(saved: ConversationContext, task: String, restore: Boolean) {
            val next = h.copy(original = h.original + C01.userMessage(5, task), state = saved.copy(policy = state.policy))
            val result = prepare(next)
            val wire = C01.captureWireBody(provider, result.request)
            val sent = (1..6).filter { "sample-$it: metric=ok" in wire }
            println("$task: manual=${saved.trimmed.first().manual} result=${result.record?.result} sent=$sent")
            assertEquals(if (restore) listOf(1, 2) else emptyList<Int>(), sent)
            if (restore) {
                assertEquals("restored", result.record?.result)
            } else {
                assertEquals(saved.trimmed, result.state.trimmed)
                for (unit in h.units.filter { it.part is UIMessagePart.Tool }.take(2)) {
                    assertTrue(h.byId.getValue(unit.messageId).historyRef(unit.index) in wire)
                }
            }
        }
        val compare = "不要修改文件但请对比 $price 的新旧版本"
        checkNext(folded.state, "不再对比 $price 的新旧版本", restore = false)
        checkNext(folded.state, compare, restore = true)
        checkNext(manual, compare, restore = false)
    }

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
        val reply = C01.assistantMessage(2, reads.take(150), stepCount = 150)
        for (verb in listOf("检查", "对比", "通读", "跨轮")) {
            val messages = if (verb == "跨轮") listOf(question("对比"), reply, C01.userMessage(3, "比较两个方案的费用"))
                else listOf(question(verb), reply)
            val h = originalWorkload(messages, state)
            val plan = maxPlan(h)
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
