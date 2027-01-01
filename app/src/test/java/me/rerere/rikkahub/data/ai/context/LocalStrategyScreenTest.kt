package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.context.ContextBaselineWorkloads as C01
import me.rerere.rikkahub.data.ai.context.ContextBaselineWorkloads.LongLoopWorkload
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.minutes

/** C07.1B. Probe schedules and task length belong to the consumer, never to a selector. */
class LocalStrategyScreenTest : LocalStrategyReplay() {
    private val backlog = C01.longLoopWithBacklog()
    private val sliding = C01.longLoopSlidingOneBatchPerStep()
    private val slidingRules = listOf(Rule.F, Rule.C, Rule.FIRST, Rule.EDGE, Rule.WAIT, Rule.SINGLE,
        Rule.LOSS, Rule.NET, Rule.PREDICT, Rule.RATE, Rule.ROLL, Rule.PACED)

    private fun LongLoopWorkload.configure(
        steps: Int = stepAdditions.size, target: Int = preferenceTokens, rate: Int = 75, expansion: Int = 0,
    ) = copy(stepAdditions = stepAdditions.take(steps), preferenceTokens = target,
        initialState = initialState.copy(policy = initialState.policy.copy(
            triggerTokens = target, targetPercent = rate, expansionPercent = expansion)))

    private suspend fun compare(
        label: String, task: LongLoopWorkload, rules: List<Rule>, keep: Int = 0,
        probes: List<Probe> = emptyList(), controls: Map<Int, Control> = emptyMap(), prose: Int = 0,
        quote: Quote = Quote.UNKNOWN, invalidateAt: Int? = null, missing: Boolean = false,
        seed: List<Boolean> = emptyList(),
    ): Map<Rule, List<Step>> {
        val runs = rules.associateWith { rule ->
            val window = MainInputWindow()
            if (seed.isNotEmpty()) {
                val scope = SampleScope(task.name, emptyList(), emptySet(), InputPreference(task.preferenceTokens))
                for ((index, hit) in seed.withIndex()) {
                    val size = task.preferenceTokens + if (hit) -1000 else 1000
                    val b = RequestBudget(size, 400_000, 0, 100)
                    val change = window.compare(scope, b, b, null, 0)
                    window.complete(scope, C01.fixedUuid(8000 + index), b, change, TokenUsage(size, 128), true, 0)
                }
                check(window.feedback?.hits == 15 && window.feedback?.consecutive == 0)
            }
            val policy = if (rule == Rule.C) FrozenC06 else ScreeningPolicy(rule, quote.rates) { window.samples }
            simulate(task, "$label $rule k$keep $quote", keep, policy, quote, probes = probes, controls = controls,
                prose = prose, invalidateAt = invalidateAt, missing = missing, window = window).also { run ->
                if (seed.isNotEmpty()) {
                    val hits = seed + run.map { it.input <= task.preferenceTokens }
                    println("windows $label $rule ${hits.windowed(20).map { row -> row.count { it } }}")
                }
            }
        }
        val first = runs.getValue(rules.first())
        for ((rule, run) in runs.entries.drop(1)) {
            val index = (0 until minOf(first.size, run.size)).firstOrNull { first[it].wire != run[it].wire }
            if (index == null) {
                check(first.size == run.size)
                println("split $label $rule same")
            } else {
                val a = first[index]
                val b = run[index]
                assertEquals(a.business, b.business)
                assertEquals(a.before, b.before)
                if (a.groups != null && b.groups != null) assertEquals(a.groups, b.groups)
                println("split $label $rule ${a.decision()} vs ${b.decision()}")
            }
        }
        return runs
    }

    private fun List<Step>.wire() = map { it.wire }
    private fun List<Step>.cost(quote: Quote = Quote.CACHE) = sumOf { it.price(checkNotNull(quote.rates)).high }
    private fun List<Step>.edits() = count { it.removed.isNotEmpty() }
    private fun List<Step>.hits(size: Int = 272_000) = count { it.input <= size }

    @Test fun stockAndExposure() = runTest(timeout = 5.minutes) {
        val rules = listOf(Rule.F, Rule.C, Rule.TAIL, Rule.FIRST, Rule.EDGE, Rule.WAIT, Rule.LOSS, Rule.NET, Rule.PACED)
        val runs = compare("stock", backlog, rules)
        val all = runs.getValue(Rule.F)
        val early = runs.getValue(Rule.FIRST)
        val edge = runs.getValue(Rule.EDGE)
        // First lookup cue and four existing progress reminders with recent refs.
        assertEquals(2_030_886 + C01.FOUR_REMINDERS_AND_LOOKUP, all.sumOf { it.input })
        assertEquals(6_211_360 + C01.FOUR_REMINDERS_AND_LOOKUP, runs.getValue(Rule.C).sumOf { it.input })
        assertEquals(setOf("backlog-1"), all[1].removed - early[1].removed)
        assertEquals(setOf("recent-29-a", "recent-29-b"), all[1].removed - edge[1].removed)
        check(all.edits() == 1 && runs.getValue(Rule.TAIL).edits() > 1)
        check(all[1].extraLoss!! > 200_000 && all[1].remaining!! < 25_000)
        assertEquals(all[1].extraLoss!! - (all[1].before - all[1].input), all[1].extraWork)
        assertEquals(all.wire(), runs.getValue(Rule.NET).wire())
        assertEquals(all.wire(), runs.getValue(Rule.PACED).wire())
        check(runs.getValue(Rule.LOSS)[1].removed.isEmpty())
        val invalid = compare("changed-tools", backlog.configure(steps = 3), listOf(Rule.F, Rule.LOSS, Rule.NET), invalidateAt = 2)
        for (run in invalid.values) {
            assertEquals(0, run[1].p0)
            assertEquals(0, run[1].extraLoss)
            assertEquals(all[1].removed, run[1].removed)
        }
    }

    // Five non-overlapping pages of ONE source. Insert equal-width sentinels, not a probe
    // id or future target in the prompt. Also ask for the first page again while visible.
    private fun pages(id: String): Pair<LongLoopWorkload, List<Probe>> {
        val reply = backlog.initialMessages.last()
        val probes = (1..5).map { Probe(it + 1, id, "cell_${it}_verified", 1024 * it) }
        val parts = reply.parts.map { part ->
            if (part !is UIMessagePart.Tool || part.toolCallId != id) return@map part
            val output = part.output.single() as UIMessagePart.Text
            var text = output.text
            for (probe in probes) {
                val pos = text.indexOf("module=core_runtime", probe.offset + 64)
                check(pos in probe.offset..probe.offset + 180)
                text = text.replaceRange(pos, pos + probe.evidence.length, probe.evidence)
            }
            part.copy(output = listOf(output.copy(text = text)))
        }
        return backlog.copy(initialMessages = backlog.initialMessages.dropLast(1) + reply.copy(parts = parts)) to
            (probes.take(1) + probes)
    }

    @Test fun repeatedAndRecentEvidence() = runTest(timeout = 5.minutes) {
        val rules = listOf(Rule.F, Rule.C, Rule.FIRST, Rule.EDGE)
        for ((id, exception) in listOf("backlog-1" to Rule.FIRST, "recent-29-a" to Rule.EDGE)) {
            val (task, probes) = pages(id)
            val noRead = compare("$id-none", task, rules)
            val reads = compare("$id-pages", task, rules, probes = probes)
            for (rule in rules) {
                val run = reads.getValue(rule)
                val control = noRead.getValue(rule)
                assertEquals(control.take(2).wire(), run.take(2).wire())
                if (rule == Rule.F) check(run.size == 29 && run.none { it.restored.isNotEmpty() })
                if (rule == exception) assertEquals(control.wire(), run.wire())
            }
            check(noRead.getValue(exception).cost() > noRead.getValue(Rule.F).cost())
            assertEquals(exception == Rule.FIRST, reads.getValue(exception).cost() < reads.getValue(Rule.F).cost())
        }
        val needs = (29..30).flatMap { n -> listOf("a", "b").map { Probe(2, "recent-$n-$it", "recent-file-$n-$it: metric=ok") } }
        val pressure = compare("parallel", backlog.configure(steps = 8), rules, probes = needs)
        assertEquals(10, pressure.getValue(Rule.F).size)
        assertEquals(8, pressure.getValue(Rule.EDGE).size)
    }

    @Test fun adjacentDependencies() = runTest(timeout = 4.minutes) {
        // Always verify the business result three batches back, not the latest physical
        // position (a lookup adds a model request of its own). No future need enters choice.
        val probes = (2..24).map { business ->
            val step = 8 + business - 3
            val id = if (step <= 8) "slide-init-$step" else "slide-step-$step"
            Probe(business, id, "$id: metric=ok")
        }
        val runs = compare("adjacent", sliding, listOf(Rule.F, Rule.C, Rule.FIRST, Rule.EDGE, Rule.PACED), probes = probes)
        val fixed = runs.getValue(Rule.F)
        check(fixed[2].business == 2 && runs.getValue(Rule.EDGE)[2].business == 3)
        check(runs.values.all { it.none { step -> step.restored.isNotEmpty() } })
    }

    @Test fun processedAndActivated() = runTest(timeout = 4.minutes) {
        val ids = setOf("recent-30-a", "recent-30-b")
        val mark = mapOf(2 to Control("processed", ids.joinToString(",")))
        val activate = mark + (3 to Control("activate", ids.first()))
        val task = backlog.configure(steps = 8)
        val rules = listOf(Rule.F, Rule.C, Rule.EDGE, Rule.WAIT, Rule.FIRST, Rule.PACED)
        val base = compare("plain", task, rules)
        val marked = compare("advice", task, rules, controls = mark)
        val active = compare("again", task, rules, controls = activate)
        val explicit = compare("explicit", task, listOf(Rule.F, Rule.C), 8, controls = mark)
        // At business #7 batch 30 is eighth from the end. At #8 it is ninth and can leave.
        for (run in explicit.values) {
            check(run.take(7).none { step -> step.removed.any(ids::contains) })
            assertEquals(listOf(MarkStatus.HELD, MarkStatus.HELD), run[1].marks)
        }
        check(explicit.getValue(Rule.C)[7].removed.containsAll(ids))
        assertEquals(ids, marked.getValue(Rule.F)[1].removed - base.getValue(Rule.F)[1].removed)
        assertEquals(listOf(MarkStatus.SELECTED, MarkStatus.SELECTED), marked.getValue(Rule.F)[1].marks)
        for ((rule, run) in active) {
            assertEquals(marked.getValue(rule).take(2).wire(), run.take(2).wire())
            check(run.drop(2).none { step -> step.removed.any(ids::contains) })
            if (rule != Rule.WAIT) assertEquals(ids, run[2].restored)
        }
        check(active.getValue(Rule.WAIT).none { step -> (step.removed + step.restored).any(ids::contains) })
        val processed = compare("marked-edge", task, listOf(Rule.EDGE), controls = mapOf(2 to Control("processed", "recent-29-a,recent-29-b")))
        check("recent-29-a" in processed.getValue(Rule.EDGE)[1].removed)
        val first = compare("marked-first", task, listOf(Rule.FIRST), controls = mapOf(2 to Control("processed", "backlog-1")))
        check("backlog-1" in first.getValue(Rule.FIRST)[1].removed)
    }

    @Test fun finiteWaitAndBatch() = runTest(timeout = 5.minutes) {
        for (keep in listOf(0, 8)) {
            val runs = compare("slide$keep", sliding, slidingRules, keep)
            val fixed = runs.getValue(Rule.F)
            val wait = runs.getValue(Rule.WAIT)
            val cues = if (keep == 0) C01.FOUR_REMINDERS_AND_LOOKUP else C01.LOOKUP_CUE_TOKENS
            assertEquals(cues + if (keep == 0) 6_208_143 else 6_455_493, fixed.sumOf { it.input })
            assertEquals(cues + if (keep == 0) 6_224_115 else 6_479_445, runs.getValue(Rule.C).sumOf { it.input })
            check(wait[1].removed.isEmpty() && wait[1].choice.deferred == ResearchCode.WAIT_BATCH)
            check(wait[2].removed.containsAll(fixed[1].removed) && wait[2].removed.size > fixed[1].removed.size)
            val stopped = compare("short$keep", sliding.configure(steps = 2), listOf(Rule.F, Rule.WAIT), keep)
            for ((rule, run) in stopped) assertEquals(runs.getValue(rule).take(2).wire(), run.wire())
            assertEquals(wait.wire(), runs.getValue(Rule.PREDICT).wire())
            assertEquals(runs.getValue(Rule.RATE).wire(), runs.getValue(Rule.ROLL).wire())
            if (keep == 8) {
                check(wait.edits() < fixed.edits() && wait.cost() < fixed.cost() && wait.hits() < fixed.hits())
                assertEquals(runs.getValue(Rule.C).wire(), runs.getValue(Rule.PACED).wire())
            } else {
                assertEquals(fixed.wire(), runs.getValue(Rule.PACED).wire())
                check(wait.cost() > fixed.cost())
            }
        }
    }

    // Same full growth and start. Exchange 6K of tool result for 6K of non-trimmable
    // assistant prose in each response, including the three initially recent responses.
    private fun stream(prose: Int): LongLoopWorkload {
        fun tool(n: Int) = C01.shellCall("batch-$n", n, "check $n", C01.asciiBlock("log-$n", 7950 - prose).replace('\n', ' '))
        val parts = buildList {
            for (n in 1..3) {
                if (prose > 0) add(UIMessagePart.Text(C01.asciiBlock("prior-$n", prose)))
                add(tool(n))
            }
        }
        val reply = backlog.initialMessages.last().copy(parts = parts, committedPartCount = parts.size, stepCount = 3)
        return backlog.copy(name = "flow-$prose", initialMessages = listOf(
            C01.userMessage(501, C01.asciiBlock("constraints", 231_300).replace('\n', ' ')), reply,
        ), stepAdditions = (4..23).map(::tool))
    }

    @Test fun sameGrowthDifferentRecovery() = runTest(timeout = 5.minutes) {
        val rules = listOf(Rule.F, Rule.C, Rule.WAIT, Rule.PREDICT, Rule.PACED)
        val enough = compare("replenish", stream(0), rules)
        val scarce = compare("scarce", stream(6000), rules, prose = 6000)
        val activate = compare("reactivate", stream(0).configure(steps = 8), rules,
            controls = mapOf(4 to Control("activate", "batch-4")))
        for (rule in rules) {
            val plenty = enough.getValue(rule)
            val little = scarce.getValue(rule)
            val changed = activate.getValue(rule)
            check(plenty.size == 20 && little.size == 20)
            assertEquals(plenty.take(3).wire(), changed.take(3).wire())
            check(changed.none { "batch-4" in it.removed })
        }
        val full = enough.getValue(Rule.F)
        val thin = scarce.getValue(Rule.F)
        for (i in 1 until 20) {
            val growth = checkNotNull(full[i].growth)
            check(growth in 7900..8150)
            assertEquals(growth, thin[i].growth)
        }
        check(full.hits() == 20 && thin.hits() < 5 && thin.last().input > 350_000)
        assertEquals(full.take(3).map { it.before }, thin.take(3).map { it.before })
        assertEquals(enough.getValue(Rule.WAIT).wire(), enough.getValue(Rule.PREDICT).wire())
        assertEquals(thin.wire(), scarce.getValue(Rule.PREDICT).wire())
        check(scarce.getValue(Rule.WAIT).edits() < thin.edits())
        for (rule in listOf(Rule.WAIT, Rule.PREDICT)) {
            val waited = enough.getValue(rule)
            check("batch-4" in waited[3].removed)
            check(activate.getValue(rule)[3].input > waited[3].input + 7000)
        }
    }

    @Test fun actualPreferenceResponse() = runTest(timeout = 6.minutes) {
        val rules = listOf(Rule.F, Rule.C, Rule.RATE)
        for (target in listOf(264_000, 272_000, 288_000)) {
            val water = compare("water$target", sliding.configure(target = target), rules)
            val first = water.getValue(Rule.F).first { it.removed.isNotEmpty() }
            check(first.before > target)
            if (target == 264_000) check(first.business == 1)
            if (target == 288_000) check(first.business > 4)
        }
        for (rate in ConversationContextPolicy.targets) {
            val task = sliding.configure(rate = rate)
            val adaptive = compare("rate$rate", task, rules)
            val fixed = compare("feedback$rate", task, rules + Rule.PACED, keep = 8)
            val kept = when (rate) { 60, 70 -> 4; 90, 95 -> 2; else -> 3 }
            assertEquals(10 - kept, adaptive.getValue(Rule.F)[1].removed.size)
            assertEquals(2, fixed.getValue(Rule.F)[1].removed.size)
            assertEquals(fixed.getValue(Rule.C).wire(), fixed.getValue(Rule.PACED).wire())
        }
        // 13% over on the first step. Expansion stops a wait; it must not stop dispatch.
        for (extension in ConversationContextPolicy.expansions) {
            val task = backlog.configure(steps = 4, target = 240_000, expansion = extension)
            val runs = compare("extension$extension", task, listOf(Rule.F, Rule.C, Rule.WAIT))
            val wait = runs.getValue(Rule.WAIT)
            assertEquals(extension >= 25, wait.first().removed.isEmpty())
            check(wait.size == 4 && wait[1].input < task.preferenceTokens)
        }
    }

    @Test fun sameRatioDifferentExpiringSamples() = runTest(timeout = 4.minutes) {
        val rules = listOf(Rule.RATE, Rule.ROLL, Rule.C)
        fun hits(n: Int, total: Int) = List(total) { it >= total - n }
        val improving = hits(4, 8) + hits(11, 12)
        val worsening = hits(8, 8) + hits(7, 12)
        // Seed has no last prefix, hence no measured growth. Auto expansion blocks even
        // the first wait; retain that negative control and fix both arms at 10% to isolate order.
        val cold = sliding.configure(steps = 8, target = 270_000)
        val auto = compare("11auto", cold, rules, keep = 8, seed = improving)
        check(auto.values.all { it.first().removed.isNotEmpty() })
        val task = cold.configure(expansion = 10)
        val better = compare("11stay", task, rules, keep = 8, seed = improving)
        val worse = compare("7stay", task, rules, keep = 8, seed = worsening)
        check(better.getValue(Rule.ROLL).first().removed.isEmpty())
        check(worse.getValue(Rule.ROLL).first().removed.isNotEmpty())
        assertEquals(better.getValue(Rule.RATE).first().wire, worse.getValue(Rule.RATE).first().wire)
        assertEquals(better.getValue(Rule.RATE).wire(), better.getValue(Rule.ROLL).wire())
        check(worse.getValue(Rule.ROLL).hits(task.preferenceTokens) < worse.getValue(Rule.RATE).hits(task.preferenceTokens))
    }

    // A small early cut can avoid a whole crossing, but invalidates a large unchanged suffix.
    private fun earlyBreak(): LongLoopWorkload {
        val log = C01.shellCall("old", 1, "check", C01.asciiBlock("old-log", 5000))
        val answer = C01.assistantMessage(511, listOf(log, UIMessagePart.Text(C01.asciiBlock("plan", 262_000))), stepCount = 1)
        val running = backlog.initialMessages.last().copy(parts = emptyList(), committedPartCount = 0, stepCount = 0)
        return backlog.copy(name = "early-break", initialMessages = listOf(
            C01.userMessage(510, "Investigate"), answer, C01.userMessage(512, C01.asciiBlock("constraints", 50)), running,
        ), stepAdditions = (1..10).map { C01.shellCall("next-$it", it, "check $it", C01.asciiBlock("new-$it", 1100)) })
            .configure(target = 300_000)
    }

    @Test fun tierIsAnEconomicChoice() = runTest(timeout = 5.minutes) {
        val rules = listOf(Rule.F, Rule.C, Rule.AVOID, Rule.ECON)
        for ((task, keep) in listOf(backlog to 0, sliding to 0, sliding to 8)) {
            val whole = compare("tier$keep", task, rules, keep, quote = Quote.WHOLE)
            val priced = whole.getValue(Rule.ECON)
            check(priced.first().input <= 270_000 && priced.cost(Quote.WHOLE) < whole.getValue(Rule.F).cost(Quote.WHOLE))
            assertEquals(whole.getValue(Rule.AVOID).wire(), priced.wire())
            val excess = compare("excess$keep", task, rules, keep, quote = Quote.EXCESS)
            for (rule in listOf(Rule.AVOID, Rule.ECON)) assertEquals(whole.getValue(Rule.F).wire(), excess.getValue(rule).wire())
        }
        val task = earlyBreak()
        val long = compare("warm10", task, rules, quote = Quote.WHOLE)
        for (n in listOf(3, 10)) {
            val warm = if (n == 10) long else compare("warm3", task.configure(steps = n), rules, quote = Quote.WHOLE)
            for (rule in rules) assertEquals(long.getValue(rule).take(n).wire(), warm.getValue(rule).wire())
            val avoid = warm.getValue(Rule.AVOID)
            val econ = warm.getValue(Rule.ECON)
            check(avoid[2].input <= 270_000 && econ[2].input > 270_000 && econ[2].removed.isEmpty())
            check(avoid[2].extraLoss!! > 250_000)
            assertEquals(n == 3, econ.cost(Quote.WHOLE) < avoid.cost(Quote.WHOLE))
        }
        val natural = compare("natural", task.configure(steps = 3), rules, quote = Quote.WHOLE, invalidateAt = 3)
        val missing = compare("missing", task.configure(steps = 3), rules, quote = Quote.WHOLE, missing = true)
        check(natural.getValue(Rule.ECON)[2].extraLoss == 0 && natural.getValue(Rule.ECON)[2].removed == setOf("old"))
        check(missing.getValue(Rule.ECON).none { it.measured || it.removed.isNotEmpty() })
        for (quote in listOf(Quote.UNKNOWN, Quote.CACHE, Quote.FLAT, Quote.EXCESS)) {
            val noTier = compare("control", task.configure(steps = 3), rules, quote = quote)
            for (rule in listOf(Rule.AVOID, Rule.ECON)) assertEquals(noTier.getValue(Rule.F).wire(), noTier.getValue(rule).wire())
        }
    }
}
