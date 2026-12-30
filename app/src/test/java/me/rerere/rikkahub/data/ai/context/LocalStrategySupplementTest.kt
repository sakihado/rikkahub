package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.context.ContextBaselineWorkloads as C01
import me.rerere.rikkahub.data.ai.context.ContextBaselineWorkloads.LongLoopWorkload
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.ai.history.historyRef
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryTool
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.minutes

/** B2. Require fewer complete lookups than PLUS/EDGE to justify use feedback. Reject rent
 * unless it beats simple stock including short tasks, wrong guesses and local work. */
class LocalStrategySupplementTest : LocalStrategyReplay() {
    private val info = listOf(Arm.F, Arm.C, Arm.PLUS, Arm.USE, Arm.EDGE)
    private val timing = listOf(Arm.HOLD, Arm.C, Arm.MERGE, Arm.STOCK, Arm.RENT)
    private val sliding = C01.longLoopSlidingOneBatchPerStep()
    private val backlog = C01.longLoopWithBacklog()

    private fun LongLoopWorkload.goal(target: Int) = copy(preferenceTokens = target,
        initialState = initialState.copy(policy = initialState.policy.copy(triggerTokens = target, targetPercent = 75)))

    private suspend fun runPair(
        label: String, task: LongLoopWorkload, arms: List<Arm>, probes: List<Probe> = emptyList(),
        controls: Map<Int, Control> = emptyMap(), quote: Quote = Quote.UNKNOWN, keep: Int = 0,
        changeAt: Int? = null, switchAt: Int? = null, hit: Int = 85, missing: Boolean = false,
        coldAt: Int? = null, cap: Int = 400_000,
    ): Map<Arm, List<Step>> {
        var reference: List<Step>? = null
        return arms.associateWith { arm ->
            val window = MainInputWindow()
            val selector = SupplementPolicy(arm, quote.rates, window)
            val steps = simulate(task, "b2 $label $arm", keep, selector, quote, probes = probes, controls = controls,
                window = window, hitPercent = hit, changeAt = changeAt, switchAt = switchAt, missing = missing,
                coldAt = coldAt, cap = cap)
            check(steps.all { it.actual == arm.name || it.actual.startsWith("C:") })
            val base = reference ?: steps.also { reference = it }
            val first = steps.zip(base).indexOfFirst { (a, b) -> a.wire != b.wire }
            if (first < 0) check(steps.size == base.size) else {
                assertEquals(base[first].business, steps[first].business)
                assertEquals(base[first].before, steps[first].before)
            }
            val a = steps.getOrNull(first)
            val firstWire = if (a == null) "-" else "${first + 1}:${a.before}>${base[first].input}/${a.input}"
            val read = steps.count { it.lookup }
            assertEquals(task.stepAdditions.size + read, steps.size)
            val fallbacks = steps.mapIndexedNotNull { index, row ->
                if (row.actual == arm.name) null else "${index + 1}:${row.actual}"
            }.joinToString(",").ifEmpty { "-" }
            println("b2 $label $arm split=$firstWire extra=$read signalScans=${selector.scans} fallback=$fallbacks " +
                "unknown=${steps.count { it.extraLoss == null }}")
            println("b2path $label $arm " + steps.mapIndexed { i, row ->
                "${i + 1}:${row.business}${if (row.lookup) 'r' else 'b'}:${row.actual}:${row.before}>${row.input}:" +
                    "${row.p0}/${row.p1}:${row.tested}:${row.removed.joinToString(",")}/${row.restored.joinToString(",")}:" +
                    "${row.read}/${row.output}:${row.wire.take(16)}"
            }.joinToString(" "))
            steps
        }
    }

    @Test fun ordinaryAge() = runTest(timeout = 5.minutes) {
        val stock = runPair("backlog", backlog, info)
        val none = runPair("sliding", sliding, info)
        assertEquals(listOf(2030886, 6211360, 6208143, 6224115), listOf(stock, none).flatMap { runs ->
            listOf(Arm.F, Arm.C).map { arm -> runs.getValue(arm).sumOf { it.input } }
        })
        for (distance in listOf(3, 5)) {
            val needs = (2..24).map { n ->
                val step = 8 + n - distance
                val id = if (step <= 8) "slide-init-$step" else "slide-step-$step"
                Probe(n, id, "$id: metric=ok")
            }
            val runs = runPair("lag$distance", sliding, info, needs)
            assertEquals(runs.getValue(Arm.EDGE).map { it.wire }, runs.getValue(Arm.PLUS).map { it.wire })
            assertEquals(if (distance == 3) 4 else 12, runs.getValue(Arm.F).count { it.lookup })
            for ((arm, steps) in runs) {
                assertEquals(none.getValue(arm).take(2).map { it.wire }, steps.take(2).map { it.wire })
                check(steps.none { it.restored.isNotEmpty() })
            }
        }
        val task = sliding.copy(stepAdditions = sliding.stepAdditions.take(8)).goal(120_000)
        val heavy = runPair("floor", task, info)
        check(heavy.values.all { run -> run.all { it.input > 120_000 } })
        check(heavy.getValue(Arm.EDGE).first().input < heavy.getValue(Arm.PLUS).first().input)
        val cap = runPair("capacity", sliding.copy(stepAdditions = sliding.stepAdditions.take(5)), info, cap = 275_000)
        for (arm in info - Arm.C) {
            check(cap.getValue(arm).first().actual == "C:capacity")
            assertEquals(cap.getValue(Arm.C).first().wire, cap.getValue(arm).first().wire)
        }
        val marks = mapOf(2 to Control("processed", "recent-30-a,recent-30-b"), 3 to Control("activate", "recent-30-a"))
        for (keep in listOf(0, 8)) {
            val runs = runPair("react$keep", backlog.copy(stepAdditions = backlog.stepAdditions.take(6)), info,
                controls = marks, keep = keep)
            for (run in runs.values) {
                val ids = setOf("recent-30-a", "recent-30-b")
                if (keep == 0) {
                    check(run[1].removed.containsAll(ids))
                    assertEquals(ids, run[2].restored)
                } else check(run.none { row -> row.removed.any(ids::contains) })
            }
        }
    }

    // Already performed work: two separate successful page checks, not a forecast based on
    // the consumer schedule. Delay pressure until both checks leave the normal recent set.
    @Test fun recentDirectUse() = runTest(timeout = 4.minutes) {
        val id = "backlog-9"
        val old = backlog.initialMessages.last()
        val needs = (1..4).map { Probe(it + 4, id, "checked_page_$it", 2048 + it * 1024) }
        val parts = old.parts.map { tool ->
            if (tool !is UIMessagePart.Tool || tool.toolCallId != id) return@map tool
            val output = tool.output.single() as UIMessagePart.Text
            var text = output.text
            for (need in needs) {
                val offset = text.indexOf("module=core_runtime", need.offset + 64)
                text = text.replaceRange(offset, offset + need.evidence.length, need.evidence)
            }
            tool.copy(output = listOf(output.copy(text = text)))
        }
        val messages = backlog.initialMessages.dropLast(1) + old.copy(parts = parts)
        val branch = originalWorkload(messages, backlog.initialState).modelBranch
        val row = branch.single { it.getTools().any { tool -> tool.toolCallId == id } }
        val ref = row.historyRef(0)
        val reader = ConversationHistoryReader(ToolOutputStore.inDirectory(folder.root), C01.fixedUuid(7100)) { branch }
        val checks = (1..2).map { n ->
            val args = buildJsonObject { put("action", "read"); put("ref", ref); put("offset", n * 512); put("limit", 512) }
            val page = createConversationHistoryTool(reader).execute(args)
            check("backlog-log-9" in (page.single() as UIMessagePart.Text).text)
            UIMessagePart.Tool("prior-$n", "conversation_history", args.toString(), page, executionScope = "baseline-scope",
                startedAt = C01.fixedInstant, finishedAt = C01.fixedInstant)
        }
        val task = backlog.copy(initialMessages = messages, stepAdditions = checks + backlog.stepAdditions.take(10)).goal(278_000)
        val stop = runPair("used-stop", task, info)
        val again = runPair("used-again", task, info, needs)
        for (arm in info) {
            assertEquals(stop.getValue(arm).take(5).map { it.wire }, again.getValue(arm).take(5).map { it.wire })
            check(again.getValue(arm).none { it.restored.isNotEmpty() })
        }
        check(id in stop.getValue(Arm.F)[4].removed && id !in stop.getValue(Arm.USE)[4].removed)
        assertEquals(4, again.getValue(Arm.F).count { it.lookup })
        assertEquals(0, again.getValue(Arm.USE).count { it.lookup })
        val single = task.copy(stepAdditions = listOf(C01.shellCall("first", 1, "check", C01.asciiBlock("other", 150))) +
            task.stepAdditions.drop(1))
        val once = runPair("used-once", single, listOf(Arm.F, Arm.USE), needs)
        assertEquals(once.getValue(Arm.F).map { it.wire }, once.getValue(Arm.USE).map { it.wire })
    }

    private fun logs(size: Int = 12_000, length: Int = 12): LongLoopWorkload {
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

    @Test fun whenToMove() = runTest(timeout = 6.minutes) {
        val task = logs()
        val mark = mapOf(2 to Control("processed", "late"))
        for (target in listOf(272_000, 0)) {
            val runs = runPair("append$target", task.goal(target), timing, controls = mark)
            check(runs.values.all { it.first().wire == runs.getValue(Arm.HOLD).first().wire })
            check(runs.getValue(Arm.MERGE).all { it.removed.isEmpty() })
            val later = runPair("behind$target", task.goal(target), timing, controls = mark, changeAt = 2)
            val early = runPair("ahead$target", task.goal(target), timing,
                controls = mapOf(2 to Control("processed", "early")), changeAt = 2)
            for (run in listOf(runs, later, early)) check(run.values.flatten().none { it.actual.startsWith("C:") })
            val merged = later.getValue(Arm.MERGE)[1]
            check(merged.removed == setOf("late") && merged.extraLoss == 0 && merged.p0!! in 99_000..101_000)
            check(early.getValue(Arm.STOCK)[1].extraLoss!! in 49_000..51_000)
            check(early.getValue(Arm.MERGE)[1].removed.isEmpty())
        }
    }

    @Test fun timingControls() = runTest(timeout = 6.minutes) {
        val task = logs().goal(0)
        val mark = mapOf(2 to Control("processed", "late"))
        val small = logs(size = 5000).goal(0)
        val smaller = runPair("small", small, timing, controls = mark)
        check(smaller.getValue(Arm.STOCK).all { it.removed.isEmpty() })
        val joint = runPair("both", task, timing, controls = mapOf(2 to Control("processed", "early,late")), changeAt = 2)
        check(joint.getValue(Arm.MERGE)[1].removed.isEmpty())
        assertEquals(setOf("early", "late"), joint.getValue(Arm.STOCK)[1].removed)
        val early = runPair("cold", task, timing, controls = mapOf(1 to Control("processed", "late")))
        check(early.getValue(Arm.STOCK).first().removed == setOf("late"))
        check(early.getValue(Arm.MERGE).first().removed.isEmpty())
        // Same appended work. Neither a missing report, nor zero cache, nor an incomparable
        // target can establish an earlier structural break. Time alone is covered by B1.
        val holdMerge = listOf(Arm.HOLD, Arm.MERGE)
        val few = logs(length = 4).goal(0)
        val switched = runPair("route", few, holdMerge, controls = mark, switchAt = 2)
        val missing = runPair("missing", few, holdMerge, controls = mark, missing = true)
        val zero = runPair("zero", few, holdMerge, controls = mark, hit = 0)
        for (run in listOf(switched, missing, zero)) {
            assertEquals(run.getValue(Arm.HOLD).map { it.wire }, run.getValue(Arm.MERGE).map { it.wire })
        }
        check(switched.getValue(Arm.MERGE)[1].p0 == null)
        check(missing.getValue(Arm.MERGE)[1].p0 != null)
        val ordinary = runPair("ordinary", few, timing, changeAt = 2)
        check(ordinary.values.flatten().none { it.removed.isNotEmpty() })
        // Confirm a genuinely unsuitable F request is routed to C, not classified as a win.
        val adaptive = runPair("notF", few, listOf(Arm.C, Arm.F), controls = mark)
        check(adaptive.getValue(Arm.F).all { it.actual == "C:adaptive" })
        val reset = runPair("reset", task, timing, controls = mark + mapOf(
            3 to Control("activate", "late"), 4 to Control("release", "late"), 5 to Control("processed", "late")))
        val rent = reset.getValue(Arm.RENT)
        check(rent[1].tested.endsWith(":0") && rent[2].tested == "-" && rent[4].tested.endsWith(":0"))
        check(rent[6].removed == setOf("late"))
        check(rent.dropWhile { "late" !in it.removed }.drop(1).all { it.tested == "-" })
    }

    @Test fun costsAndReversals() = runTest(timeout = 6.minutes) {
        val mark = mapOf(2 to Control("processed", "late"))
        val task = logs().goal(0)
        val noReads = runPair("long", task, timing, controls = mark)
        val cold = runPair("restart", task, timing, controls = mark, coldAt = 2)
        for (arm in timing) {
            val warm = noReads.getValue(arm)
            val fresh = cold.getValue(arm)
            assertEquals(warm.first().wire, fresh.first().wire)
            assertEquals(warm[1].before, fresh[1].before)
            check(fresh[1].p0 == null && warm[1].p0 != null)
        }
        val short = runPair("short", logs(length = 2).goal(0), timing, controls = mark)
        for (arm in timing) assertEquals(noReads.getValue(arm).take(2).map { it.wire }, short.getValue(arm).map { it.wire })
        val again = (1..4).map { Probe(4 + it, "late", "verify_page_$it", 1024 * it) }
        val pages = task.initialMessages.map { row ->
            row.copy(parts = row.parts.map edit@{ part ->
                if (part !is UIMessagePart.Tool || part.toolCallId != "late") return@edit part
                val body = part.output.single() as UIMessagePart.Text
                var text = body.text
                for (probe in again) {
                    val start = text.indexOf("module=core_runtime", probe.offset + 64)
                    text = text.replaceRange(start, start + probe.evidence.length, probe.evidence)
                }
                part.copy(output = listOf(body.copy(text = text)))
            })
        }
        val changed = task.copy(initialMessages = pages)
        val control = runPair("pages", changed, timing, controls = mark)
        val reads = runPair("reread", changed, timing, again, mark)
        val merge = runPair("merge-read", changed, timing, again, mark, changeAt = 2)
        for (arm in timing) {
            assertEquals(control.getValue(arm).take(5).map { it.wire }, reads.getValue(arm).take(5).map { it.wire })
            check(reads.getValue(arm).none { it.restored.isNotEmpty() })
        }
        check(merge.getValue(Arm.MERGE).count { it.lookup } == 4)
        check(reads.getValue(Arm.STOCK).count { it.lookup } == 4)
        for (hit in listOf(0, 100)) {
            val sensitivity = runPair("hit$hit", task, timing, controls = mark, hit = hit)
            for (arm in timing - Arm.C) assertEquals(noReads.getValue(arm).map { it.wire }, sensitivity.getValue(arm).map { it.wire })
        }
        for (quote in listOf(Quote.FLAT, Quote.CACHE)) runPair("quote$quote", task, timing, controls = mark, quote = quote)
        // Marked stock far from the unchanged tail: same size and work, different break cost.
        val ahead = runPair("early", task, timing, controls = mapOf(2 to Control("processed", "early")))
        check(ahead.getValue(Arm.STOCK)[1].extraLoss!! > noReads.getValue(Arm.STOCK)[1].extraLoss!!)
        fun Map<Arm, List<Step>>.delta(arm: Arm): Double {
            fun bill(key: Arm) = getValue(key).sumOf { it.price(checkNotNull(Quote.CACHE.rates)).high }
            return bill(arm) - bill(Arm.HOLD)
        }
        check(short.delta(Arm.STOCK) > 0 && noReads.delta(Arm.STOCK) < 0 && ahead.delta(Arm.STOCK) > 0)
        check(merge.delta(Arm.MERGE) > 0 && reads.delta(Arm.STOCK) > 0)
    }
}
