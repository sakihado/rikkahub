package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.TokenDetails
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.argumentTokens
import me.rerere.ai.util.callEnvelopeTokens
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.context.ContextBaselineWorkloads as C01
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.tools.SESSION_STATE
import me.rerere.rikkahub.data.ai.tools.SessionStateTool
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryTool
import me.rerere.rikkahub.data.model.ConversationContext
import me.rerere.rikkahub.data.model.withRecord
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.math.roundToLong

/** C01 v2 business stream shared by the A controls and B ablations. No live transport. */
abstract class LocalStrategyReplay {
    @get:Rule val folder = TemporaryFolder()

    internal object Watermark : ResourcePolicy by WorkloadPolicy {
        override suspend fun choose(limits: SelectionTargets, offers: MaintenanceCandidates): Selection {
            val base = offers.original
            if (base.budget.inputTokens <= limits.input.trigger) return Selection(base)
            val all = offers.trims().filter { !it.soft && it.savedTokens > 0 }
            if (all.isEmpty()) return Selection(base)
            return Selection(checkNotNull(offers.trim(base, all)), reason = "preference")
        }
    }

    internal enum class Quote(val rates: RequestRates?) {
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
            check(limits.input.mode == SelectionMode.AUTOMATIC && (!limits.input.allowHandoff || delegate === WorkloadPolicy))
            return delegate.choose(limits, object : MaintenanceCandidates by offers {
                override suspend fun trims() = offers.trims().also { groups = it.map(TrimGroup::changes) }
            })
        }
    }

    internal data class Step(
        val business: Int, val wire: String, val before: Int, val input: Int, val read: Int,
        val extraLoss: Int?, val removed: Set<String>, val groups: List<List<MaterialChange>>?,
        val paths: List<ResearchEvent.Path>, val choice: ResearchEvent.Choice,
        val p0: Int?, val p1: Int?, val restored: Set<String>, val marks: List<MarkStatus>,
        val trials: List<Int>, val growth: Int?, val measured: Boolean, val output: Int,
        val actual: String, val lookup: Boolean, val tested: String,
    ) {
        // Structural floors, not the billed misses (input - read). Keep cold start separate.
        val remaining get() = p1?.let { input - it }
        val extraWork get() = if (p0 != null && p1 != null) (input - p1) - (before - p0) else null

        fun price(rates: RequestRates): PriceRange = checkNotNull(rates.reported(
            TokenDetails(input = input, cacheRead = read, cacheWrite = input - read, output = output),
        ).total)

        fun decision() = "$business:$before groups=${groups?.size} ${choice.reason}/${choice.deferred} " +
            paths.joinToString { "${it.input}/${it.rewrite}/${it.tier}${if (it.selected) "*" else ""}" } +
            " -> $input $removed trial=$trials prefix=$p0/$p1 growth=$growth"
    }

    internal data class Probe(val at: Int, val id: String, val evidence: String, val offset: Int = 0)
    internal data class Control(val action: String, val ids: String)

    // Model the start barrier and the completed sibling of a mixed business call. The v2
    // converter requires completed inputs; validate the scripted receipt with the real tool.
    private fun Control.receipt(business: Int, step: Int): UIMessagePart.Tool {
        val args = buildJsonObject { put("action", action); put("ref", ids.split(',').joinToString(",") { "call:$it" }) }
        return UIMessagePart.Tool("control-$business", SESSION_STATE, args.toString(),
            listOf(UIMessagePart.Text("Session change accepted.")), stepIndex = step, executionScope = "baseline-scope",
            startedAt = C01.fixedInstant, finishedAt = C01.fixedInstant)
    }

    private suspend fun ContextHistory.confirmControl(): ContextHistory {
        val row = committedReply
        val tool = row.parts.last() as UIMessagePart.Tool
        val pending = tool.copy(output = emptyList(), outcomeUnknown = true, finishedAt = null, retired = false)
        val start = row.copy(parts = row.parts.dropLast(1) + pending)
        val snapshot = copy(original = original.dropLast(1) + start)
        val host = SessionStateTool()
        val definition = host.definition("baseline-scope") { snapshot to row.answerOrInput }
        check(definition.execute(tool.inputAsJson()) == tool.output && host.awaitingResult)
        val change = checkNotNull(host.committed(row, this))
        return copy(state = state.copy(work = state.work + change))
    }

    internal fun logs(size: Int = 12_000, length: Int = 12): C01.LongLoopWorkload {
        val backlog = C01.longLoopWithBacklog()
        fun log(id: String) = C01.assistantMessage(if (id == "early") 601 else 603,
            listOf(C01.shellCall(id, 1, "check $id", C01.asciiBlock(id, size).replace('\n', ' '))), stepCount = 1)
        val empty = backlog.initialMessages.last().copy(parts = emptyList(), committedPartCount = 0, stepCount = 0)
        val messages = listOf(C01.userMessage(600, C01.asciiBlock("constraints", 50_000)), log("early"),
            C01.userMessage(604, C01.asciiBlock("scope", 50_000 - size)), C01.assistantMessage(605, listOf(UIMessagePart.Text("ok"))),
            C01.userMessage(602, "phase A\n" + C01.asciiBlock("context", 50_000)), log("late"),
            C01.userMessage(606, C01.asciiBlock("plan", 18_000)), empty)
        val work = (1..length).map { C01.shellCall("check-$it", it, "inspect $it", C01.asciiBlock("result-$it", 550)) }
        return backlog.copy(name = "logs", initialMessages = messages, stepAdditions = work)
    }

    internal suspend fun simulate(
        task: C01.LongLoopWorkload, label: String, keep: Int, resource: ResourcePolicy,
        quote: Quote = Quote.UNKNOWN, cap: Int = 400_000, coarse: Boolean = false, enabled: Boolean = true,
        probes: List<Probe> = emptyList(), controls: Map<Int, Control> = emptyMap(),
        prose: Int = 0, invalidateAt: Int? = null, missing: Boolean = false,
        window: MainInputWindow = MainInputWindow(),
        hitPercent: Int = 85, changeAt: Int? = null, switchAt: Int? = null, coldAt: Int? = null,
        allowHandoff: Boolean = false, switchModel: Boolean = false,
    ): List<Step> {
        val model = C01.defaultModel(providerInputLimit = cap)
        val provider = C01.defaultResponsesProvider().copy(models = listOf(model))

        val defaultCompiler = C01.offlineCompiler(provider, model)
        val tools = C01.baselineTools()
        val params = TextGenerationParams(model, tools = tools, sessionId = task.name)
        val policy = task.initialState.policy.copy(enabled = enabled, allowHandoff = allowHandoff, keepRecentAgentSteps = keep)
        var state = originalWorkload(task.initialMessages, task.initialState.copy(policy = policy)).state
        val file = folder.newFile()
        val preference = policy.triggerTokens.takeIf { it > 0 }?.let { InputPreference(it, policy.targetPercent) }
        val scope = SampleScope(task.name, emptyList(), emptySet(), preference)
        var live = window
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

        suspend fun send(business: Int, addition: UIMessagePart.Tool, lookup: Boolean = false): Pair<ContextHistory, String>? {
            val next = checkNotNull(reply.stepCount) + 1
            val control = controls[business]?.takeUnless { lookup }
            val parts = buildList {
                addAll(reply.parts)
                if (!lookup && prose > 0) add(UIMessagePart.Text(C01.asciiBlock("conclusion-$business", prose)))
                add(addition.copy(stepIndex = next))
                if (control != null) add(control.receipt(business, next))
            }
            reply = reply.copy(parts = parts, committedPartCount = parts.size, stepCount = next)
            // WorkChange is already bound to v2 coordinates, not a C01 v1 slot to convert.
            val raw = originalWorkload(task.initialMessages.dropLast(1) + reply, state.copy(work = emptyList())).copy(state = state)
            val history = if (control == null) raw else raw.confirmControl()
            state = history.state
            val settings = if (invalidateAt != null && business >= invalidateAt) {
                // Same schema size; the reordered tool table breaks the natural prefix, not the branch.
                params.copy(tools = tools.reversed())
            } else params
            // The test arm sees only the committed branch, never the probe schedule or future edits.
            val arm = resource as? SupplementPolicy
            arm?.bind(history)
            if (!lookup && business == coldAt) {
                live = MainInputWindow()
                previous = null
                arm?.previousPrefix = null
            }
            val trace = Trace(resource)
            val events = mutableListOf<ResearchEvent>()
            val research = ContextResearch({ true }, { events.add(it) }, { error("lost observation") })
            val now = steps.size.toLong() + 1
            val switched = switchAt != null && business >= switchAt
            val target = if (switched && switchModel) C01.defaultModel(9002, "alternate-model", providerInputLimit = cap) else model
            val route = if (switched) provider.copy(baseUrl = "https://other.invalid", models = listOf(target)) else provider
            val compiler = if (switched) C01.offlineCompiler(route, target) else defaultCompiler
            val manager = ContextManager(route, meter = AppRequestMeter, policy = trace) { _, _ -> error("no handoff") }
            val current = if (switched) SampleScope("other", emptyList(), emptySet(), preference) else scope
            val outlook = live.outlook(current, quote.rates, now)
            check((outlook.feedback == null) == (preference == null))
            val prepared = try {
                manager.prepare(history, { throw it }, previous, outlook = outlook, research = research) {
                    compiles++
                    val request = compiler.compile(it, settings.copy(model = target), null)
                    // Equal-size synthetic instruction in the same slot in *every* projection.
                    val changed = if (changeAt == null) request else request.copy(messages = request.messages.map { row ->
                        if (row.id != C01.fixedUuid(602)) row else row.copy(parts = row.parts.map { part ->
                            if (part !is UIMessagePart.Text || business < changeAt) part
                            else part.copy(text = part.text.replace("phase A", "phase B"))
                        })
                    })
                    changed.measure(route, trackPrefix = true, meter = AppRequestMeter)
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
            check(state.checkpoints.isEmpty() && state.work == history.state.work && state.trimmed.none { it.manual })
            val removed = (state.trimmed - prior).map { it.toolCallId }.toSet()
            val folded = state.trimmed.map { it.toolCallId }.toSet()
            val guard = ProtectionWindow(history, prepared.baseline)
            val held = history.facts.groups.filterKeys { guard.soft(it) }.values.flatten()
                .mapNotNull { it.part as? UIMessagePart.Tool }.map { it.toolCallId }.toSet()
            val sent = prepared.request.messages.flatMap { it.getTools() }.associateBy { it.toolCallId }
            val runningTools = reply.getTools()
            val runningIds = runningTools.mapTo(mutableSetOf()) { it.toolCallId }
            for (part in task.initialMessages.dropLast(1).flatMap { it.getTools() } + runningTools) {
                if (part.toolName == SESSION_STATE) {
                    check(sent[part.toolCallId]?.input == "{}" && sent[part.toolCallId]?.output == part.output)
                    continue
                }
                if (part.toolCallId in held) check(part.toolCallId !in removed)
                if (controls.isEmpty() && part.toolCallId in runningIds) {
                    val age = if (keep > 0) keep else when (policy.targetPercent) {
                        60, 70 -> 4
                        90, 95 -> 2
                        else -> 3
                    }
                    if (checkNotNull(part.stepIndex) > next - age) check(part.toolCallId !in folded)
                }
                check((sent[part.toolCallId]?.output == part.output) == (part.toolCallId !in folded)) { part.toolCallId }
            }
            val wire = C01.captureWireBody(route, prepared.request)
            if (changeAt != null) check((if (business < changeAt) "phase A" else "phase B") in wire)
            check(addition.toolCallId in wire && target.modelId in wire && "conversation_history" in wire)
            check(if (state.pins.isEmpty()) "constraints: metric=ok" in wire else
                "core-spec: metric=ok" in wire && "design-doc: metric=ok" in wire)
            val change = outlook.compare(prepared.baseline, budget)
            val size = budget.inputTokens
            check(size == budget.localTokens)
            val prefix = checkNotNull(budget.prefix)
            arm?.previousPrefix = prefix.commonTokens(prefix)
            val last = previous?.prefix
            if (last != null && business != switchAt) check(change.additionalRewrite != null && change.selected.reuse.possible != null)
            val read = if (coarse) {
                if (last != null && prefix.extends(last) && prefix.hintTokens == last.hintTokens) size * 85 / 100 else 0
            } else minOf(size, change.selected.reuse.possible ?: 0) * hitPercent / 100
            // Mixed calls are not free: debit the extra output envelope and arguments once,
            // in addition to measuring the actual replayed receipt in every subsequent input.
            val output = 128 + if (control == null) 0 else (parts.last() as UIMessagePart.Tool).let {
                (it.callEnvelopeTokens() + it.argumentTokens()).toInt()
            }
            val usage = if (missing) null else TokenUsage(size, output, read,
                details = if (coarse) null else TokenDetails(size, 0, read, size - read, output))
            previous = budget.observation(usage)
            check((previous == null) == missing)
            val sample = live.complete(current, C01.fixedUuid(7000 + steps.size), budget, change, usage, true, now)
            if (missing) check(sample?.report == InputReport.MISSING && sample.cacheRead == null)
            else check(sample?.measured == size && sample.cacheRead == read.takeUnless { coarse && it == 0 })
            if (preference == null) check(live.feedback == null)
            val paths = events.filterIsInstance<ResearchEvent.Path>()
            val actual = arm?.actual ?: when (resource) {
                FrozenC06 -> "C"
                WorkloadPolicy -> "E"
                else -> "control"
            }
            if (policy.enabled && (actual == "E" || actual == "C" || actual.startsWith("C:"))) {
                val selected = paths.single { it.selected }
                if (prefix.hintTokens == 0L) check(selected.input == size) else check(selected.input < size)
                check(paths.all { (it.cost == null) == (quote.rates == null || actual == "E" && it.reusable == null) })
                check(paths.all { it.tier == quote.rates?.tier?.exposure(it.input..it.input) })
            }
            steps += Step(business, fingerprint(wire), prepared.baseline.inputTokens, size, read, change.additionalRewrite,
                removed, trace.groups, paths, events.filterIsInstance<ResearchEvent.Choice>().single(),
                change.baseline.reuse.possible, change.selected.reuse.possible,
                (prior - state.trimmed).map { it.toolCallId }.toSet(), events.filterIsInstance<ResearchEvent.Processed>().map { it.status },
                events.filterIsInstance<ResearchEvent.Candidate>().mapNotNull { it.tokens }, change.growth,
                sample.measured != null, output, actual, lookup, arm?.comparison ?: "-")

            if (business == 2 && task.name == "long_loop_backlog" && !lookup) {
                for (probe in listOf("backlog-1" to "backlog-log-1", "recent-24-a" to "recent-file-24-a",
                    "recent-29-a" to "recent-file-29-a")) check(("${probe.second}: metric=ok" in wire) == (probe.first !in folded))
            }
            return history.copy(state = state) to wire
        }

        check(probes.all { it.at in 1..task.stepAdditions.size } && controls.keys.all { it in 1..task.stepAdditions.size })
        for ((index, addition) in task.stepAdditions.withIndex()) {
            val business = index + 1
            var response = send(business, addition) ?: break
            // Ask only after seeing the request. A miss must produce a genuine history receipt
            // AND a complete extra request before any further work. Never ask again for a visible page.
            for (probe in probes.filter { it.at == business }) {
                val (history, wire) = response
                if (probe.evidence in wire) continue
                check(state.trimmed.any { it.toolCallId == probe.id })
                val branch = history.modelBranch
                val row = branch.single { it.getTools().any { tool -> tool.toolCallId == probe.id } }
                val ref = row.historyRef(row.parts.indexOfFirst { (it as? UIMessagePart.Tool)?.toolCallId == probe.id })
                check(ref in wire) { "missing outgoing reference for ${probe.id}" }
                val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(folder.root), C01.fixedUuid(7100)) { branch }
                val args = buildJsonObject {
                    put("action", "read"); put("ref", ref); put("limit", 512)
                    if (probe.offset != 0) put("offset", probe.offset)
                }
                val result = createConversationHistoryTool(reader).execute(args)
                check(probe.evidence in (result.single() as UIMessagePart.Text).text)
                val id = if (probes.size == 1) "lookup" else "lookup-${steps.size}"
                val read = UIMessagePart.Tool(id, "conversation_history", args.toString(), result, executionScope = "baseline-scope",
                    startedAt = C01.fixedInstant, finishedAt = C01.fixedInstant)
                response = checkNotNull(send(business, read, lookup = true))
                check(probe.evidence in response.second)
            }
        }
        check((interrupted != null) == (cap == 300_000))
        check(steps.map { it.business }.distinct() == (1..(interrupted?.minus(1) ?: task.stepAdditions.size)).toList())
        val name = "${task.name} $label ${interrupted ?: "ok"}"
        val perf = "${elapsed(start)}ms ${(heap() - startHeap).coerceAtLeast(0) / 1024}KiB"
        report(name, steps, policy.triggerTokens, compiles, measurements, perf)
        return steps
    }

    private fun report(label: String, steps: List<Step>, limit: Int, compiles: Int, measures: Int, perf: String) {
        val sizes = steps.map { it.input }
        val prices = Quote.entries.mapNotNull { it.rates }.joinToString("/") { rates ->
            val cost = steps.map { it.price(rates) }.reduce(PriceRange::plus)
            listOf(cost.low.roundToLong(), cost.high.roundToLong()).distinct().joinToString("..")
        }
        val compliance = if (limit <= 0) "ok=NA rolling=NA excess=NA" else {
            val over = sizes.map { (it - limit).coerceAtLeast(0) }
            val streak = over.runningFold(0) { n, x -> if (x == 0) 0 else n + 1 }.max()
            val rolling = sizes.windowed(20).map { row -> row.count { it <= limit } }
            "ok=${over.count { it == 0 }} rolling=${rolling.minOrNull()}..${rolling.maxOrNull()} excess=${over.max()}/$streak"
        }
        println("matrix $label n=${sizes.size} sum=${sizes.sum()} read=${steps.sumOf { it.read }} " +
            "size=${sizes.min()}/${sizes.sorted()[(sizes.size - 1) / 2]}/${sizes.max()} $compliance " +
            "edits=${steps.count { it.removed.isNotEmpty() }}/${steps.sumOf { it.removed.size }} " +
            "loss=${steps.mapNotNull { it.extraLoss }.sum()} tier=${sizes.count { it > 270_000 }} " +
            "compile=$compiles/$measures prices=$prices $perf scans=${steps.count { it.groups != null }} " +
            "reported=${steps.count { it.measured }} output=${steps.sumOf { it.output }} " +
            "reprocess=${steps.mapNotNull { it.remaining }.sum()}/${steps.mapNotNull { it.extraWork }.sum()} " +
            "restore=${steps.sumOf { it.restored.size }} wait=${steps.filter { it.choice.deferred == ResearchCode.WAIT_BATCH }.map { it.business }}")
        println("trajectory $label ${steps.joinToString { "${it.input}${if (it.removed.isEmpty()) "" else "*"}" }}")
    }
}
