package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.ai.context.eval.Exercise.*
import me.rerere.rikkahub.data.ai.context.eval.Strategy.*
import me.rerere.rikkahub.data.repository.HistoryDatabase
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.minutes

internal data class Pairing(val task: Exercise, val target: Int, val arms: List<Strategy>, val keep: Int = 0)

internal val matrix = listOf(
    Pairing(T2_NEAR, 17000, listOf(F, C06, EDGE, OFF)),
    Pairing(T2_COMPARE, 17000, listOf(F, C06)),
    Pairing(T2_INDEPENDENT, 17000, listOf(F, C06)),
    Pairing(T2_BASE, 13500, listOf(F, C06, USE)),
    Pairing(T2_LATE, 13500, listOf(F, C06, USE)),
    Pairing(T2_EIGHT, 22500, listOf(F, C06, PACED), keep = 8),
    Pairing(T1_MATURE, 0, listOf(HOLD, C06, MERGE, F)),
    Pairing(T1_ORDER, 15000, listOf(F, C06)),
    Pairing(T1_EARLY, 15000, listOf(F, C06)),
    Pairing(T1_OTHER, 15000, listOf(F, C06)),
    Pairing(T1_RECENT, 15000, listOf(F, C06)),
    Pairing(T3_OPEN, 8000, listOf(F, C06)),
    Pairing(T3_RETEST, 8000, listOf(F, C06)),
    Pairing(T4, 8000, listOf(F, C06)),
)

internal const val SEED = 71

class StrategyTrialTest {
    private suspend fun TestScope.exercise(
        plan: Pairing, arm: Strategy, funds: Allowance, base: List<Sent>? = null,
        observe: Boolean = true, directory: File? = null,
    ): List<Sent> {
        val root = Files.createTempDirectory("journal").toFile()
        val start = System.nanoTime()
        fun heap() = Runtime.getRuntime().run { totalMemory() - freeMemory() }
        val before = heap()
        try {
            return HistoryDatabase().use { db ->
                db.create()
                val trial = Trial(this, db, root, arm, plan.target, plan.keep, observe, funds)
                trial.start()
                val problem = Problem(plan.task, SEED)
                trial.endpoint.reply = Script()::respond
                val answers = problem.prompts.mapIndexed { i, prompt ->
                    problem.supply(trial.desk, i)
                    trial.turn(prompt)
                }
                trial.finish()
                val failures = problem.grade(trial.desk, answers)
                val reads = trial.desk.reads
                val steps = trial.endpoint.steps
                check(steps.first().hit == 0 && steps.first().budget.comparison?.baseline?.reuse?.common == null)
                check(steps.all { it.parsed > 0 && it.coverage > 0 })
                if (plan.task == T4 && observe) check(steps.sumOf { it.notes } == 2)
                if (plan.task == T3_OPEN || plan.task == T3_RETEST) check(steps.sumOf { it.recalled } == 1)
                val row = report(plan, arm, steps, base ?: steps, failures, reads.size - reads.distinct().size,
                    (System.nanoTime() - start) / 1_000_000, heap() - before).toString()
                check(listOf(FAKE, "/workspace", "tool_calls", "assistant", "messages", "trace-", "commit=").none { it in row })
                directory?.resolve("report.jsonl")?.appendText("$row\n")
                if (failures.isNotEmpty()) directory?.resolve("stop")?.writeText("task_failed")
                check(failures.isEmpty()) { "${plan.task} $arm $failures" }
                steps
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun matrix() = runTest(timeout = 6.minutes) {
        val directory = System.getenv("C071C_RUN")?.let { run ->
            val sha = checkNotNull(System.getenv("C071C_SHA"))
            require(run.matches(Regex("[0-9a-f]{32}")) && sha.matches(Regex("[0-9a-f]{40}")))
            File("../build/context-trials/$run").also { dir ->
                check(dir.isDirectory && dir.resolve("version").createNewFile())
                dir.resolve("version").writeText("C071C-1 $run $sha")
            }
        }
        val funds = Allowance(requests = 600, receipts = directory?.resolve("receipts"))
        val common = mutableMapOf<Strategy, List<String>>()
        for (plan in matrix) {
            var base: List<Sent>? = null
            var production: List<Sent>? = null
            for (arm in plan.arms) {
                val steps = exercise(plan, arm, funds, base, directory = directory)
                val control = base ?: steps.also { base = it }
                if (arm == C06) production = steps
                val split = compare(control, steps)
                if (arm == F && plan.target == 0) {
                    check(steps.all { it.decision.fallback == "adaptive" && !it.decision.qualified })
                    check(compare(checkNotNull(production), steps).attribution == "none" && split.attribution == "fallback")
                }
                println("${plan.task} $arm ${control.size}->${steps.size} $split q=${steps.count { it.decision.qualified }} " +
                    "r=${steps.sumOf { it.recalled }} m=${steps.sumOf { it.marked }} notes=${steps.sumOf { it.notes }}")
                check(split.attribution !in listOf("unexplained", "behavior", "length", "different_input"))
                if (arm in listOf(EDGE, USE, MERGE, PACED)) {
                    check(split.attribution == "policy" && split.firstWire == split.firstChoice)
                    val i = checkNotNull(split.firstWire) - 1
                    val d = steps[i].decision
                    check(d.before == control[i].decision.before && d.groups > 0 && d.fallback.isEmpty())
                    if (arm != MERGE) check(d.pool == control[i].decision.pool)
                    when (arm) {
                        EDGE -> check(steps.sumOf { it.recalled } == 0 && control.sumOf { it.recalled } == 1)
                        USE -> check(steps.take(i).sumOf { it.recalled } == 2 &&
                            if (plan.task == T2_BASE) steps.size < control.size else steps.size > control.size)
                        MERGE -> check(steps.take(i).sumOf { it.marked } == 1 && steps[i].budget.comparison?.additionalRewrite == 0)
                        PACED -> check(plan.keep == 8 && steps.count { it.decision.groups == 1 && it.decision.qualified } > 1)
                        else -> error("unexpected strategy")
                    }
                }
                if (plan.task in listOf(T1_ORDER, T1_EARLY, T1_RECENT)) {
                    val prefix = steps.takeWhile { it.round < 3 }.map { it.wire }
                    check(common.getOrPut(arm) { prefix } == prefix)
                }
            }
        }
        check(funds.pending == 0L)
        println("mock ${funds.attempts} requests, ${funds.reserved} inputs, ${funds.generated} outputs")
    }

    @Test fun controls() = runTest(timeout = 2.minutes) {
        val funds = Allowance()
        for (task in listOf(T2_BASE, T1_MATURE)) {
            val pair = matrix.single { it.task == task }
            val arm = if (task == T2_BASE) USE else MERGE
            val enabled = exercise(pair, arm, funds)
            val disabled = exercise(pair, arm, funds, observe = false)
            check(compare(enabled, disabled).attribution == "none")
            check(disabled.sumOf { it.projections } == 0 && enabled.all { it.projections > 0 })
        }
    }
}
