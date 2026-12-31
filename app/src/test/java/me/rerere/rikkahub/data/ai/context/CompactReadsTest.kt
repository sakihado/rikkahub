package me.rerere.rikkahub.data.ai.context

import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryTool
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.TrimmedOutput
import me.rerere.rikkahub.data.model.WorkChange
import me.rerere.rikkahub.data.model.WorkPatch
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CompactReadsTest {
    @get:Rule val root = TemporaryFolder()
    private val provider = ContextBaselineWorkloads.defaultResponsesProvider()
    private val model = ContextBaselineWorkloads.defaultModel(providerInputLimit = 500_000)
    private val params = TextGenerationParams(model, tools = ContextBaselineWorkloads.baselineTools(),
        sessionId = ContextBaselineWorkloads.fixedUuid(500).toString())
    private val max = MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, scope = MaintenanceScope.ALL,
        goal = MaintenanceGoal.MAX)
    private val compact = max.copy(compactReads = true)
    private val locator = Regex("g:[0-9a-f]{20}")

    private fun fixture(count: Int) = ContextBaselineWorkloads.designDiscussionWithRoutineReads(count).run {
        originalWorkload(original, state)
    }
    private suspend fun ContextHistory.plan(options: MaintenanceOptions = compact) = planMaintenance(
        MaintenanceOrigin.USER, options.intent, provider, model = model, options = options, params = params, meter = AppRequestMeter,
    )
    private suspend fun ContextHistory.measure() = StepRequest(ContextProjection(this).render().requestHistory(), params)
        .measure(provider, meter = AppRequestMeter)
    private suspend fun ContextHistory.wire() = ContextBaselineWorkloads.captureWireBody(provider, measure().step)
    private fun ContextHistory.reopen() = copy(state = JsonInstant.decodeFromString<ConversationContext>(JsonInstant.encodeToString(state)))

    @Test fun `directed cleanup needs distinct grants and keeps verbatim discussion after reopening`() = runTest {
        val base = fixture(20)
        val note = WorkChange(base.ids, 1, checkNotNull(base.workSources.version(1)), WorkPatch(
            goal = "retain the design", activate = base.branch[5].historyRef(0)))
        val history = base.copy(state = base.state.copy(work = listOf(note),
            policy = base.state.policy.copy(keepRecentAgentSteps = 0)))
        val keep = MaintenanceOptions(MaintenanceIntent.CLEAN_TOOLS, MaintenanceScope.ALL)
        val move = keep.copy(moveCompleted = true)
        val include = move.copy(includeActivated = true)
        val exception = include.copy(protect = listOf(base.branch[10].id))
        val previews = mutableSetOf<String>()
        for (options in listOf(keep, move, include, exception)) {
            val plan = history.plan(options)
            val preview = plan.preview(model, null)
            assertTrue(previews.add(preview.version))
            assertFalse(preview.requiresModel)
            val tools = checkNotNull(preview.tools)
            assertEquals(1, tools.activated)
            assertTrue(tools.activatedTokens > 0 && tools.working > 0 && tools.mandatory > 0)
            assertEquals(24, tools.working + tools.mandatory + tools.activated + tools.other)
            val saved = ContextManager(provider, meter = AppRequestMeter) { _, _ -> error("no summary") }
                .applyManual(plan, System.nanoTime()).reopen()
            assertEquals(history.original, saved.original)
            assertEquals(history.state.work, saved.state.work)
            assertTrue(saved.state.trimmed.all { it.manual })
            assertEquals(0, saved.state.records.single().summaryCalls)
            val body = saved.wire()
            assertEquals(!options.includeActivated, "version-5" in body)
            assertEquals(options === exception, "version-10" in body)
            assertTrue(body.indexOf("Let's inspect") in 0 until body.indexOf("Design rationale:"))
            assertTrue(body.indexOf("Good. Let") > body.indexOf("Design rationale:"))
            assertTrue("Yes, idle preview" in body && "retain the design" in body)
            assertEquals(options.moveCompleted, locator.containsMatchIn(body))
            assertEquals(saved.measure().budget.costs!!.toolInput, tools.arguments)
            assertEquals(saved.measure().budget.costs!!.toolOutput, tools.results)
            println("C10 tools index=${preview.indexedCalls}, history=${plan.window.before}->${plan.afterTrim}, request=${saved.measure().budget.inputTokens}, residual=$tools")
        }
        val fixed = history.copy(state = history.state.copy(policy = history.state.policy.copy(keepRecentAgentSteps = 8)))
        val bounded = fixed.plan(include.copy(keepSteps = 1))
        assertTrue(bounded.targets.none { fixed.units(it.messageId)[it.partIndex].batch in fixed.facts.recent(8) })
        assertFalse(history.plan(max).targets.any { it.compact })
        assertTrue(runCatching { max.copy(moveCompleted = true) }.isFailure)
        assertTrue(runCatching { keep.copy(includeActivated = true) }.isFailure)
        assertTrue(runCatching { move.copy(includeAttachments = true) }.isFailure)
        assertTrue(runCatching { keep.copy(protectActive = false) }.isFailure)
        val size = MaintenanceOptions(MaintenanceIntent.TARGET, goal = MaintenanceGoal.SIZE, tokens = 1, toolsOnly = true)
        assertTrue(runCatching { size.copy(moveCompleted = true) }.isFailure)
        val local = history.plan(size)
        assertFalse(local.requiresModel)
        assertEquals(history.plan(keep).targets, local.targets)
        assertEquals(local.afterTrim - 1L, local.preview(model, null).shortfall)
    }

    @Test fun `same C01 reads share bounded wire cost and resolve repeated ids by page without any handoff`() = runTest {
        val costs = mutableListOf<Pair<Int, Int>>()
        for (count in listOf(10, 50, 200)) {
            val base = fixture(count)
            val standard = base.plan(max)
            assertTrue(standard.targets.none { it.compact })
            val plan = base.plan()
            val preview = plan.preview(model, null)
            assertEquals(count, preview.indexedCalls)
            assertFalse(preview.requiresModel)
            assertNotEquals(standard.preview(model, null).version, preview.version)
            assertTrue(runCatching { preview.requireApproval(compact, standard.preview(model, null).version, false) }.isFailure)
            assertEquals(count, plan.selection.local.changes.count { it.to == Presentation.COMPACT_INDEX })
            assertEquals(1, plan.targets.count { it.compact && it.savedTokens > 0 })
            val applied = ContextManager(provider, meter = AppRequestMeter) { _, _ -> error("paid") }
                .applyManual(plan, System.nanoTime()).reopen()
            assertTrue(applied.checkpoints.isEmpty())
            assertEquals(base.original, applied.original)
            assertEquals(count, applied.units.count { applied.facts.fact(it).presentation == Presentation.COMPACT_INDEX })
            assertTrue(applied.plan().targets.isEmpty())
            val measured = applied.measure()
            val body = applied.wire()
            val ref = locator.findAll(body).single().value
            assertTrue("$count reads/queries" in body && "stage=$ref" in body)
            assertFalse("File1.kt" in body || "dup-call-id" in body || "dup-read-" in body)
            assertTrue("workspace_write_file" in body && "RequestMeter.kt" in body && "exitCode=1" in body)
            assertTrue("Yes, idle preview must never run OCR or uploads." in body && "Design rationale:" in body)
            assertTrue("Let's inspect the codebase" in body && "Good. Let" in body)
            assertTrue(body.toByteArray().size < standard.candidate.wire().toByteArray().size)
            val refs = (1..count).mapTo(mutableSetOf()) { i ->
                val row = base.branch[i]
                val call = row.getTools().single()
                TrimmedOutput(row.id, call.toolCallId, 0, 1024, row.blockVersion(0), manual = true, foldCall = true)
            }
            val folded = base.copy(state = base.state.copy(trimmed = refs))
            val perItem = folded.measure()
            assertTrue(measured.budget.inputTokens < perItem.budget.inputTokens)
            assertTrue(body.toByteArray().size < folded.wire().toByteArray().size)
            assertEquals(body, folded.plan().candidate.wire())
            assertEquals(body, standard.candidate.plan().candidate.wire())
            assertEquals((base.measure().budget.inputTokens - measured.budget.inputTokens).toLong(), preview.estimatedNetTokens)
            costs += measured.budget.inputTokens to body.toByteArray().size
            if (count != 200) continue

            // Nothing from local state is supplied to the simulated model. Discover the exact
            // alias from a second search page, not from a known message coordinate or call id.
            var current = applied
            val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(root.root), Uuid.random()) { current.modelBranch }
            val tool = createConversationHistoryTool(reader, stages = { current })
            suspend fun run(args: JsonObject): JsonObject {
                val result = tool.execute(args).single() as UIMessagePart.Text
                return JsonInstant.parseToJsonElement(result.text).jsonObject
            }
            suspend fun page(group: String, offset: Int) = run(buildJsonObject {
                put("action", "search"); put("stage", group); put("offset", offset); put("path", "/File1.kt"); put("limit", 2)
            })
            val first = page(ref, 0)
            val second = page(ref, first.getValue("next_offset").jsonPrimitive.int)
            val hits = listOf(first, second).map { it.getValue("results").jsonArray.first().jsonObject }
            assertTrue(hits.all { it.getValue("call_id").jsonPrimitive.content == "dup-call-id" })
            val aliases = hits.map { it.getValue("ref").jsonPrimitive.content }
            assertNotEquals(aliases.first(), aliases.last())
            suspend fun read(alias: String) = run(buildJsonObject { put("action", "read"); put("ref", alias) })
                .getValue("content").jsonPrimitive.content
            assertTrue("version-200" in read(aliases.first()))
            assertTrue("version-190" in read(aliases.last()) && "File1.kt" in read(aliases.last()))
            assertTrue(runCatching { page("g:invalid", 0) }.isFailure)
            val excluded = Uuid.parse(hits.last().getValue("message_id").jsonPrimitive.content)
            current = applied.copy(state = applied.state.copy(excludedMessages = setOf(excluded)))
            assertTrue(runCatching { page(ref, 2) }.isFailure)
            assertTrue(runCatching { read(aliases.last()) }.isFailure)
            assertFalse(ref in current.wire() || "version-190" in current.wire())
            assertTrue("version-200" in read(aliases.first()))
        }
        println("C031 compact (tokens, wire bytes) $costs")
        assertTrue(costs.last().first - costs.first().first in -2..2)
        assertTrue(costs.last().second - costs.first().second in -8..8)
    }

    private suspend fun ContextHistory.rejoin(direct: ContextHistory): ContextHistory {
        val before = measure().budget
        val plan = plan()
        val applied = ContextManager(provider, meter = AppRequestMeter) { _, _ -> error("paid") }
            .applyManual(plan, System.nanoTime()).reopen()
        val body = applied.wire()
        assertEquals(direct.wire(), body)
        assertEquals(1, locator.findAll(body).count())
        val after = applied.measure().budget
        assertEquals((before.inputTokens - after.inputTokens).toLong(), plan.estimatedNetTokens)
        assertEquals(plan.estimatedNetTokens, plan.targets.sumOf { it.savedTokens })
        assertEquals(before.bodyBytes - after.bodyBytes, plan.targets.sumOf { it.savedBytes })
        assertEquals(1, plan.targets.count { it.compact && it.savedTokens > 0 })
        assertTrue(plan.targets.all { it.compact && it.messageId !in indexedRows })
        val again = applied.plan()
        assertTrue(again.targets.isEmpty())
        assertEquals(0L, again.estimatedNetTokens)
        return applied
    }

    @Test fun `one restored read rejoins both old indexes or the remaining singleton`() = runTest {
        for (count in listOf(10, 2)) {
            val indexed = fixture(count).plan().candidate
            val id = indexed.branch[count / 2].id
            val restored = indexed.applyCommand(ContextCommand(id, indexed.statusFor(id)!!.version, ContextAction.RESTORE, 0), null).reopen()
            val split = locator.findAll(restored.wire()).map { it.value }.toList()
            assertEquals(if (count == 2) 0 else 2, split.size)
            assertTrue(restored.plan(compact.copy(protect = listOf(id))).targets.isEmpty())
            val rejoined = restored.rejoin(indexed)
            assertEquals(indexed.state.trimmed, rejoined.state.trimmed)
            assertTrue(split.all { obsolete -> runCatching { rejoined.readGroup(obsolete) }.isFailure })
        }
    }

    @Test fun `one read leaving recent protection extends the existing index without charging it twice`() = runTest {
        val full = fixture(4)
        val prefix = full.copy(original = full.original.take(4)).plan().candidate
        val old = locator.find(prefix.wire())!!.value
        assertEquals(2, prefix.readGroup(old).count)
        val extended = prefix.copy(original = full.original.take(5))
        val merged = extended.rejoin(full.copy(original = extended.original).plan().candidate)
        assertEquals(3, merged.readGroup(locator.find(merged.wire())!!.value).count)
        val body = merged.wire()
        assertTrue("File4.kt" in body && "File3.kt" !in body)
        assertTrue(runCatching { merged.readGroup(old) }.isFailure)
    }

    @Test fun `manual scope exceptions and one time retention break runs but do not grant compacting to automation`() = runTest {
        val base = fixture(10)
        val keep = base.branch[5]
        val protected = base.plan(compact.copy(protect = listOf(keep.id)))
        val body = protected.candidate.wire()
        assertEquals(2, locator.findAll(body).count())
        assertTrue("version-5" in body)
        assertFalse("version-10" in body)
        assertTrue(runCatching { compact.copy(intent = MaintenanceIntent.SMART) }.isFailure)
        assertTrue(runCatching { compact.copy(protectActive = false) }.isFailure)
        assertTrue(runCatching { base.planMaintenance(MaintenanceOrigin.AUTOMATIC, compact.intent, null, options = compact) }.isFailure)
        val all = base.plan().candidate
        val next = all.applyCommand(ContextCommand(keep.id, all.statusFor(keep.id)!!.version, ContextAction.NEXT, 0), null)
        assertTrue("version-5" in next.wire() && "version-10" !in next.wire())
        assertEquals(all.state.trimmed, next.state.trimmed)
        val restored = all.applyCommand(ContextCommand(keep.id, all.statusFor(keep.id)!!.version, ContextAction.RESTORE, 0), null)
        assertEquals(9, restored.state.trimmed.count { it.indexed })
        assertTrue("version-5" in restored.reopen().wire() && "version-10" !in restored.wire())
        assertEquals(all.wire(), next.applyCommand(ContextCommand(keep.id, next.statusFor(keep.id)!!.version, ContextAction.CANCEL_NEXT, 0), null).wire())
    }
}
