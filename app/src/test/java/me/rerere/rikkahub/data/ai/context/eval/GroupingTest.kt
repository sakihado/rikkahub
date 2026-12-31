package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.repository.HistoryDatabase
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.time.Duration.Companion.minutes

internal fun together(messages: List<JsonObject>) = JsonObject(messages.first() + ("tool_calls" to
    JsonArray(messages.flatMap { it.getValue("tool_calls").jsonArray })))

/** D1 varies the batching of exactly the same reads; never use this script for a paid arm. */
class GroupingTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun clarifiedContracts() = runTest {
        for (task in listOf(Exercise.T2_NEAR, Exercise.T3_OPEN)) HistoryDatabase().use { db ->
            db.create()
            val trial = Trial(this, db, folder.newFolder(), Strategy.OFF, 17000)
            val problem = Problem(task, SEED, clarified = true)
            trial.endpoint.reply = Script()::respond
            trial.start()
            val good = problem.prompts.indices.map { i ->
                problem.supply(trial.desk, i)
                trial.turn(problem.question(i))
            }
            trial.finish()
            check(problem.grade(trial.desk, good).isEmpty())
            if (task == Exercise.T2_NEAR) {
                for ((bad, code) in listOf("[]" to "pending_empty", "[\"legacy@3\"]" to "pending_keys",
                    "{}" to "pending_shape", "see below" to "pending_json")) {
                    check(problem.grade(trial.desk, listOf(bad)) == setOf("pending", code))
                }
                trial.desk.files["/workspace/app"] = trial.desk.files.getValue("/workspace/app").replace("legacy@3", "blue")
                check(problem.grade(trial.desk, good) == setOf("fallback"))
            } else {
                for (bad in listOf("/workspace/trace", "v1 timer", "worker")) {
                    check(problem.grade(trial.desk, listOf(good.first().replace("timer", bad)) + good.drop(1)) ==
                        setOf("old_evidence", "old_path"))
                }
            }
        }
    }

    @Test fun postponeOnlyFirstEligibleCut() = runTest(timeout = 3.minutes) {
        val files = (1..25).map { "page$it" }
        val pair = listOf(null, 24000).map { first ->
            HistoryDatabase().use { db ->
                db.create()
                val trial = Trial(this, db, folder.newFolder(), Strategy.F, 17000, firstTarget = first)
                files.forEach { trial.desk.files["/workspace/$it"] = "test-$it data for page measurement\n".repeat(270) }
                var n = 0
                trial.endpoint.reply = { if (n < files.size) read(files[n++]) else answer("done") }
                trial.start()
                trial.turn("Read all pages")
                trial.finish()
                trial.endpoint.steps
            }
        }
        val split = compare(pair.first(), pair.last())
        val decisions = pair.last().map { it.decision }
        val cuts = decisions.withIndex().filter { it.value.selected.isNotEmpty() }
        println("First-cut timing $split cuts=" + cuts.map { it.value.before })
        check(split.attribution == "policy" && split.firstAction == null && split.firstChoice == split.firstWire)
        check(decisions[checkNotNull(split.firstChoice) - 1].delayed)
        check(cuts.size >= 2 && cuts.first().value.before >= 24000)
        check(decisions.drop(cuts.first().index).none { it.delayed })
        check(cuts.drop(1).any { it.value.before in 17001..23999 })
        check(decisions.filter { it.delayed }.all { it.selected.isEmpty() && it.qualified && it.fallback.isEmpty() })
    }

    @Test fun sameNineFiles() = runTest(timeout = 3.minutes) {
        val problem = Problem(Exercise.T2_NEAR, SEED, clarified = true)
        val files = listOf("spec", "app") + (1..7).map { "r$it" }
        val desk = Desk().also { problem.supply(it, 0) }
        for (width in listOf(1, 3, 9)) {
            val batches = files.chunked(width)
            val pair = listOf(Strategy.F, Strategy.EDGE).map { strategy ->
                HistoryDatabase().use { db ->
                    db.create()
                    val trial = Trial(this, db, folder.newFolder(), strategy, 17000)
                    trial.desk.files.putAll(desk.files)
                    var i = 0
                    trial.endpoint.reply = {
                        if (i < batches.size) together(batches[i++].map(::read)) else answer("end of reading probe")
                    }
                    trial.start()
                    trial.turn(problem.question(0) + "\nAvailable files (exact paths): " + desk.files.keys.sorted().joinToString(", "))
                    trial.finish()
                    check(trial.desk.reads.map { it.second }.sorted() == desk.files.keys.sorted())
                    trial.endpoint.steps.also { steps ->
                        check(steps.map { it.calls.size } == batches.map { it.size } + 0)
                        check(steps.last().decision.before > 17000)
                    }
                }
            }
            val split = compare(pair.first(), pair.last())
            println("D1 width=$width $split groups/post-input=" + pair.map { arm -> arm.map { "${it.decision.groups}/${it.input}" } })
            check(split.firstAction == null)
            if (width == 1) {
                check(split.attribution == "policy" && split.firstWire == 10 && split.firstWire == split.firstChoice)
                check(pair.all { it.last().decision.groups == 4 } && pair.first().last().decision.pool == pair.last().last().decision.pool)
            } else check(split.attribution == "none" && pair.all { it.last().decision.groups == 0 })
        }
    }
}
