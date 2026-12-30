package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.TokenDetails
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.context.ContextBaselineWorkloads as C01
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryTool
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.withRecord
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.minutes

/** C07.1A: the C01 workload, not its old TRIM_ONLY comparator. Both choices go through SMART. */
class LocalStrategyMatrixTest {
    @get:Rule val folder = TemporaryFolder()

    private object Watermark : ResourcePolicy by WorkloadPolicy {
        override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
            val base = offers.original
            if (base.budget.inputTokens <= limits.input.trigger) return Selection(base)
            val all = offers.trims().filter { !it.soft && it.savedTokens > 0 }
            if (all.isEmpty()) return Selection(base)
            return Selection(checkNotNull(offers.trim(base, all)), reason = "preference")
        }
    }

    private enum class Arm(val keep: Int, val resource: ResourcePolicy) {
        F8(8, Watermark), C8(8, WorkloadPolicy), FA(0, Watermark), CA(0, WorkloadPolicy), OFF(8, WorkloadPolicy),
    }

    private enum class Quote(val rates: RequestRates?) {
        UNKNOWN(null),
        FLAT(RequestRates(1.0, 1.0, 1.0)),
        CACHE(RequestRates(0.05, 1.25, 1.0)),
        WHOLE(RequestRates(0.05, 1.25, 1.0, LongInputTier(270_000, 2.0, TierMode.WHOLE))),
        EXCESS(RequestRates(0.05, 1.25, 1.0, LongInputTier(270_000, 2.0, TierMode.EXCESS))),
    }

    // Observe the actual grouped offers only when requested; don't prime the selector's lazy facts.
    private class Trace(private val delegate: ResourcePolicy) : ResourcePolicy by delegate {
        var groups: List<List<MaterialChange>>? = null
        override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
            check(limits.input.mode == SelectionMode.AUTOMATIC && !limits.input.allowHandoff)
            return delegate.choose(limits, object : MaintenanceCandidates by offers {
                override suspend fun trims() = offers.trims().also { groups = it.map(TrimGroup::changes) }
            })
        }
    }

    private data class Step(
        val business: Int, val wire: String, val before: Int, val input: Int, val read: Int,
        val extraLoss: Int?, val removed: Set<String>, val groups: List<List<MaterialChange>>?,
        val paths: List<ResearchEvent.Path>, val choice: ResearchEvent.Choice,
    ) {
        fun price(rates: RequestRates): PriceRange = checkNotNull(rates.reported(
            TokenDetails(input = input, cacheRead = read, cacheWrite = input - read, output = 128),
        ).total)

        fun decision() = "$business:$before groups=${groups?.size} ${choice.reason}/${choice.deferred} " +
            paths.joinToString { "${it.input}/${it.rewrite}/${it.tier}${if (it.selected) "*" else ""}" } +
            " -> $input $removed"
    }

    private enum class Need(val id: String, val evidence: String) {
        EARLY("backlog-1", "backlog-log-1: metric=ok"),
        EDGE_8("recent-24-a", "recent-file-24-a: metric=ok"),
        EDGE_A("recent-29-a", "recent-file-29-a: metric=ok"),
    }

    @Test fun backlog() = runTest(timeout = 4.minutes) { compare(C01.longLoopWithBacklog()) }
    @Test fun sliding() = runTest(timeout = 4.minutes) { compare(C01.longLoopSlidingOneBatchPerStep()) }

    private suspend fun compare(task: C01.LongLoopWorkload) {
        val off = replay(task, Arm.OFF)
        val stopped = replay(task, Arm.OFF, cap = 300_000)
        check(stopped.size < off.size && stopped.map { it.input } == off.take(stopped.size).map { it.input })
        val arms = Arm.entries - Arm.OFF
        val unknown = arms.associateWith { replay(task, it) }
        // Planning starts from the same outbound request. Both rows must actually face a
        // different pool at the first pressure, not just different configuration labels.
        check(unknown.values.all { it.first().wire == off.first().wire && it.first().removed.isEmpty() })
        val fixed = checkNotNull(unknown.getValue(Arm.F8)[1].groups)
        val adaptive = checkNotNull(unknown.getValue(Arm.FA)[1].groups)
        check(fixed.isNotEmpty() && adaptive.size == fixed.size + 5 && adaptive.containsAll(fixed))

        fun split(label: String, left: List<Step>, right: List<Step>, sameProtection: Boolean = false) {
            val first = left.indices.firstOrNull { left[it].wire != right[it].wire }
            if (first != null) {
                val a = left[first]
                val b = right[first]
                assertEquals(a.before, b.before)
                if (sameProtection && a.groups != null && b.groups != null) assertEquals(a.groups, b.groups)
                println("split $label ${a.decision()} vs ${b.decision()}")
            } else println("split $label none")
        }
        for (quote in Quote.entries) {
            val runs = if (quote == Quote.UNKNOWN) unknown else arms.associateWith { replay(task, it, quote) }
            for ((left, right) in listOf(Arm.F8 to Arm.C8, Arm.FA to Arm.CA, Arm.F8 to Arm.FA, Arm.C8 to Arm.CA)) {
                val a = runs.getValue(left)
                val b = runs.getValue(right)
                if (quote == Quote.UNKNOWN && left.keep == right.keep) {
                    assertEquals(a[1].groups, b[1].groups)
                }
                split("$quote $left/$right", a, b, left.keep == right.keep)
            }
            if (quote != Quote.UNKNOWN) for (arm in arms) {
                val a = unknown.getValue(arm)
                val b = runs.getValue(arm)
                if (arm.resource === Watermark) assertEquals(a.map { it.wire }, b.map { it.wire })
                else split("$arm UNKNOWN/$quote", a, b, true)
            }
        }
        // Bridge to the original report convention without changing the policy or dispatch path.
        for (arm in arms) {
            val coarse = replay(task, arm, coarse = true)
            split("$arm UNKNOWN/C01", unknown.getValue(arm), coarse, true)
            if (arm.resource === Watermark) assertEquals(unknown.getValue(arm).map { it.wire }, coarse.map { it.wire })
        }
        if (task.name != "long_loop_backlog") return
        for (need in Need.entries) {
            for (arm in arms) {
                val run = replay(task, arm, need = need)
                val noRead = unknown.getValue(arm)
                assertEquals(noRead.take(2).map { it.wire }, run.take(2).map { it.wire })
                val missing = need.id in noRead[1].removed
                assertEquals(noRead.size + if (missing) 1 else 0, run.size)
                if (!missing) assertEquals(noRead.map { it.wire }, run.map { it.wire })
                else check(run[2].business == 2)
            }
        }
    }

    private suspend fun replay(
        task: C01.LongLoopWorkload, arm: Arm, quote: Quote = Quote.UNKNOWN,
        need: Need? = null, cap: Int = 400_000, coarse: Boolean = false,
    ): List<Step> {
        val model = C01.defaultModel(providerInputLimit = cap)
        val provider = C01.defaultResponsesProvider().copy(models = listOf(model))
        val compiler = C01.offlineCompiler(provider, model)
        val params = TextGenerationParams(model, tools = C01.baselineTools(), sessionId = task.name)
        val policy = task.initialState.policy.copy(enabled = arm != Arm.OFF, allowHandoff = false, keepRecentAgentSteps = arm.keep)
        var state = originalWorkload(task.initialMessages, task.initialState.copy(policy = policy)).state
        val file = folder.newFile()
        val window = MainInputWindow()
        val scope = SampleScope(task.name, emptyList(), emptySet(), InputPreference(policy.triggerTokens))
        var previous: InputObservation? = null
        var reply = task.initialMessages.last()
        val steps = mutableListOf<Step>()
        var compiles = 0
        var measurements = 0
        var interrupted: Int? = null
        val runtime = Runtime.getRuntime()
        fun heap() = runtime.totalMemory() - runtime.freeMemory()
        val startHeap = heap()
        val start = System.nanoTime()

        suspend fun send(business: Int, addition: UIMessagePart.Tool): UIMessagePart.Tool? {
            val next = checkNotNull(reply.stepCount) + 1
            reply = reply.copy(parts = reply.parts + addition.copy(stepIndex = next),
                committedPartCount = reply.parts.size + 1, stepCount = next)
            val history = originalWorkload(task.initialMessages.dropLast(1) + reply, state)
            val trace = Trace(arm.resource)
            val manager = ContextManager(provider, meter = AppRequestMeter, policy = trace) { _, _ -> error("no handoff") }
            val events = mutableListOf<ResearchEvent>()
            val research = ContextResearch({ true }, { events.add(it) }, { error("lost observation") })
            val now = steps.size.toLong() + 1
            val outlook = window.outlook(scope, quote.rates, now)
            val prepared = try {
                manager.prepare(history, { throw it }, previous, outlook = outlook, research = research) {
                    compiles++
                    compiler.compile(it, params, null).measure(provider, trackPrefix = true, meter = AppRequestMeter)
                }
            } catch (e: ContextStateException) {
                if (cap != 300_000 || !e.budgetExceeded) throw e
                interrupted = business
                return null
            } finally {
                research.result(if (interrupted == null) ResearchStage.READY else ResearchStage.BLOCKED)
                measurements += events.filterIsInstance<ResearchEvent.Result>().single().projections
            }
            val budget = prepared.budget
            budget.requireDispatch(AppRequestMeter.files, policy.strictInputTokens)
            val adopted = prepared.record?.let { prepared.state.withRecord(it) } ?: prepared.state
            file.writeText(JsonInstant.encodeToString(adopted))
            val prior = state.trimmed
            state = JsonInstant.decodeFromString<ConversationContext>(file.readText())
            check(adopted == state && state.policy == policy && state.pins == history.state.pins)
            check(state.checkpoints.isEmpty() && state.work.isEmpty() && state.trimmed.none { it.manual })
            val removed = (state.trimmed - prior).map { it.toolCallId }.toSet()
            val folded = state.trimmed.map { it.toolCallId }.toSet()
            val keep = if (arm.keep == 0) 3 else arm.keep
            val sent = prepared.request.messages.flatMap { it.getTools() }.associateBy { it.toolCallId }
            for (part in reply.getTools()) {
                if (checkNotNull(part.stepIndex) > next - keep) check(part.toolCallId !in folded)
                check((sent[part.toolCallId]?.output == part.output) == (part.toolCallId !in folded)) { part.toolCallId }
            }
            val wire = C01.captureWireBody(provider, prepared.request)
            check(addition.toolCallId in wire && model.modelId in wire && "conversation_history" in wire)
            check(if (state.pins.isEmpty()) "constraints: metric=ok" in wire else
                "core-spec: metric=ok" in wire && "design-doc: metric=ok" in wire)
            val change = outlook.compare(prepared.baseline, budget)
            val size = budget.inputTokens
            check(size == budget.localTokens)
            val prefix = checkNotNull(budget.prefix)
            val last = previous?.prefix
            if (last != null) check(change.additionalRewrite != null && change.selected.reuse.possible != null)
            val read = if (coarse) {
                if (last != null && prefix.extends(last) && prefix.hintTokens == last.hintTokens) size * 85 / 100 else 0
            } else minOf(size, change.selected.reuse.possible ?: 0) * 85 / 100
            val usage = TokenUsage(size, 128, read, details = if (coarse) null else TokenDetails(size, 0, read, size - read, 128))
            previous = checkNotNull(budget.observation(usage))
            val sample = window.complete(scope, C01.fixedUuid(7000 + steps.size), budget, change, usage, true, now)
            check(sample?.measured == size && sample.cacheRead == read.takeUnless { coarse && it == 0 })
            val paths = events.filterIsInstance<ResearchEvent.Path>()
            if (policy.enabled && arm.resource === WorkloadPolicy) {
                val selected = paths.single { it.selected }
                if (prefix.hintTokens == 0L) check(selected.input == size) else check(selected.input < size)
                check(paths.all { (it.cost == null) == (quote.rates == null) })
                check(paths.all { it.tier == quote.rates?.tier?.exposure(it.input..it.input) })
            }
            steps += Step(business, fingerprint(wire), prepared.baseline.inputTokens, size, read, change.additionalRewrite,
                removed, trace.groups, paths, events.filterIsInstance<ResearchEvent.Choice>().single())

            // The scripted consumer asks only after receiving step 2. A miss appends a genuine
            // history receipt and requires a new complete request before the next business event.
            if (business != 2 || task.name != "long_loop_backlog") return null
            if (addition.toolName != "conversation_history") {
                for (probe in Need.entries) check((probe.evidence in wire) == (probe.id !in folded))
            }
            if (need == null || need.evidence in wire) return null
            check(addition.toolName != "conversation_history" && need.id in folded)
            val branch = history.copy(state = state).modelBranch
            val row = branch.single { it.getTools().any { tool -> tool.toolCallId == need.id } }
            val ref = row.historyRef(row.parts.indexOfFirst { (it as? UIMessagePart.Tool)?.toolCallId == need.id })
            check(ref in wire) { "missing outgoing reference for ${need.id}" }
            val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(folder.root), C01.fixedUuid(7100)) { branch }
            val args = buildJsonObject { put("action", "read"); put("ref", ref); put("limit", 512) }
            val result = createConversationHistoryTool(reader).execute(args)
            check(need.evidence in (result.single() as UIMessagePart.Text).text)
            return UIMessagePart.Tool("lookup", "conversation_history", args.toString(), result, executionScope = "baseline-scope",
                startedAt = C01.fixedInstant, finishedAt = C01.fixedInstant)
        }

        for ((index, addition) in task.stepAdditions.withIndex()) {
            val lookup = send(index + 1, addition)
            if (interrupted != null) break
            if (lookup != null) check(send(index + 1, lookup) == null)
        }
        check((interrupted != null) == (cap == 300_000))
        check(steps.map { it.business }.distinct() == (1..(interrupted?.minus(1) ?: task.stepAdditions.size)).toList())
        val label = "${task.name} $arm ${if (coarse) "C01" else quote.name} ${need ?: "-"} ${interrupted ?: "ok"}"
        val perf = "${elapsed(start)}ms ${(heap() - startHeap).coerceAtLeast(0) / 1024}KiB"
        report(label, steps, task.preferenceTokens, compiles, measurements, perf)
        return steps
    }

    private fun report(label: String, steps: List<Step>, limit: Int, compiles: Int, measures: Int, perf: String) {
        val sizes = steps.map { it.input }
        val prices = Quote.entries.mapNotNull { it.rates }.joinToString("/") { rates ->
            val cost = steps.map { it.price(rates) }.reduce(PriceRange::plus)
            listOf(cost.low.roundToLong(), cost.high.roundToLong()).distinct().joinToString("..")
        }
        val over = sizes.map { (it - limit).coerceAtLeast(0) }
        val streak = over.runningFold(0) { n, x -> if (x == 0) 0 else n + 1 }.max()
        val rolling = sizes.windowed(20).map { row -> row.count { it <= limit } }
        println("matrix $label n=${sizes.size} sum=${sizes.sum()} read=${steps.sumOf { it.read }} " +
            "size=${sizes.min()}/${sizes.sorted()[(sizes.size - 1) / 2]}/${sizes.max()} ok=${over.count { it == 0 }} " +
            "rolling=${rolling.minOrNull()}..${rolling.maxOrNull()} excess=${over.max()}/$streak " +
            "edits=${steps.count { it.removed.isNotEmpty() }}/${steps.sumOf { it.removed.size }} " +
            "loss=${steps.mapNotNull { it.extraLoss }.sum()} tier=${sizes.count { it > 270_000 }} " +
            "compile=$compiles/$measures prices=$prices $perf")
        println("trajectory $label ${steps.joinToString { "${it.input}${if (it.removed.isEmpty()) "" else "*"}" }}")
    }
}
