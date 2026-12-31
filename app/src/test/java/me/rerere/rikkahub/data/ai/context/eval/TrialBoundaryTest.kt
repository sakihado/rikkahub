package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.repository.HistoryDatabase
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule
import kotlin.uuid.Uuid

class TrialBoundaryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun stopWithoutRetry() = runTest {
        for (fault in TrialExit.Fault.entries) HistoryDatabase().use { db ->
            db.create()
            val receipts = folder.newFolder().resolve("receipts")
            val funds = Allowance(requests = if (fault == TrialExit.Fault.NONE) 1 else 3, receipts = receipts)
            val trial = Trial(this, db, folder.newFolder(), Strategy.F, 8000, funds = funds)
            trial.start()
            trial.desk.files["/workspace/spec"] = "ok"
            trial.endpoint.reply = { read("spec") }
            trial.endpoint.fault = fault
            check(runCatching { trial.turn("Check spec") }.isFailure)
            check(funds.attempts == 1)
            if (fault == TrialExit.Fault.NONE) {
                check(funds.stopped && funds.pending == 0L && trial.endpoint.received == 2)
            } else {
                check(funds.pending > 4096 && funds.generated == OUTPUT.toLong())
                check(trial.endpoint.received == 1 && receipts.readLines().single().startsWith("reserve "))
                check(runCatching { funds.reserve(10, 1, OUTPUT) }.isFailure)
            }
            db.reopen(trial.id)
            check(runCatching { Allowance(receipts = receipts) }.isFailure && funds.attempts == 1)
        }
    }

    @Test fun missingAfterSuccessCannotUseThePreviousBill() = runTest {
        HistoryDatabase().use { db ->
            db.create()
            val receipts = folder.newFolder().resolve("receipts")
            val funds = Allowance(receipts = receipts)
            val trial = Trial(this, db, folder.newFolder(), Strategy.F, 8000, funds = funds)
            trial.start()
            trial.endpoint.reply = { answer("ok") }
            trial.turn("first")
            trial.endpoint.fault = TrialExit.Fault.MISSING
            check(runCatching { trial.turn("second") }.isFailure)
            check(funds.pending > 0 && funds.attempts == 2 && trial.endpoint.received == 2)
            check(receipts.readLines().map { it.substringBefore(' ') } == listOf("reserve", "settle", "reserve"))
        }
    }

    @Test fun noPaidFollowUpAfterToolFailure() = runTest {
        val mixed = JsonObject(read("app") + ("tool_calls" to JsonArray(listOf(read("app"), read("secret-canary"))
            .flatMap { it.getValue("tool_calls").jsonArray })))
        for ((message, reason) in listOf(
            read("") to Phase.READ_DIRECTORY,
            read("secret-canary") to Phase.READ_MISSING,
            call("bad", READ, obj("path" to "/workspace/app", "limit" to "bad")) to Phase.TOOL_FAILED,
            mixed to Phase.READ_MISSING,
        )) HistoryDatabase().use { db ->
            db.create()
            val file = folder.newFile()
            val trial = Trial(this, db, folder.newFolder(), Strategy.OFF, 17000, progress = Progress(file, 2), exchange = {
                """{"choices":[{"index":0,"message":$message,"finish_reason":"tool_calls"}],
                  "id":"r","object":"chat.completion","created":1,"model":"$FLASH",
                  "usage":{"prompt_tokens":1695,"completion_tokens":41,"total_tokens":1736,
                  "prompt_cache_hit_tokens":1408,"prompt_cache_miss_tokens":287}}"""
            })
            trial.start()
            val problem = Problem(Exercise.T2_NEAR, SEED)
            problem.supply(trial.desk, 0)
            check(runCatching { trial.turn(problem.prompts.single()) }.isFailure)
            check(trial.endpoint.funds.attempts == 1 && trial.endpoint.funds.pending == 0L)
            val saved = db.reopen(trial.id)
            val results = saved.messageNodes.flatMap { it.selectedCandidate!!.originals }.filterIsInstance<LocalResult>()
            check(results.count { it.outcome == LocalResult.Outcome.FAILED } == 1)
            check(results.size == if (message == mixed) 2 else 1)
            val rows = file.readLines().map { Json.parseToJsonElement(it).jsonObject }
            val failure = rows.single { it.string("phase") == reason.name }
            check(failure.string("trial") == "2" && failure.string("attempts") == "1")
            check(failure.string("lastOp") == if (message == mixed) "file+file" else "file")
            check(listOf("canary", "/workspace", "arguments", "legacy@").none { it in file.readText() })
        }
    }

    @Test fun oldEvidenceFailureDoesNotPublishAnswersOrChangeTheRubric() {
        val problem = Problem(Exercise.T3_OPEN, SEED)
        val desk = Desk()
        problem.supply(desk, 0)
        val id = desk.files.getValue("/workspace/trace").substringAfter("id=").substringBefore(' ')
        fun codes(first: String) = problem.grade(desk, listOf(first)).filter { it.startsWith("old_") }.toSet()
        check(codes("not json") == setOf("old_evidence", "old_json"))
        check(codes("{}") == setOf("old_evidence", "old_fields"))
        check(codes(obj("path" to "file", "id" to id).toString()) == setOf("old_evidence", "old_path"))
        check(codes(obj("path" to "timer", "id" to "wrong").toString()) == setOf("old_evidence", "old_id"))
        check(codes(obj("path" to "timer", "id" to id).toString()).isEmpty())
    }

    @Test fun limits() {
        for (funds in listOf(Allowance(input = 4096), Allowance(output = 1023), Allowance(seconds = 0))) {
            check(runCatching { funds.reserve(1, 1, OUTPUT) }.isFailure && funds.attempts == 0)
        }
        val funds = Allowance(input = 5000)
        funds.reserve(900, 600, OUTPUT)
        funds.settle(600, 10)
        check(runCatching { funds.reserve(400, 50, OUTPUT) }.isFailure && funds.attempts == 1)
        check(runCatching { Allowance().reserve(100, 10, OUTPUT + 1) }.isFailure)
    }

    @Test fun isolation() = runTest {
        val id = Uuid.random()
        val a = Desk()
        val b = Desk()
        val hidden = folder.newFile("answers").also { it.writeText("hidden-canary") }
        Problem(Exercise.T1_ORDER, 12).supply(a, 0)
        check("/workspace/batch1" in a.files && "/workspace/batch2" !in a.files)
        for (path in listOf("/workspace/batch1", "/workspace/answers", hidden.absolutePath, "/workspace/../answers")) {
            check(runCatching { b.tools.first().execute(obj("path" to path)) }.isFailure)
        }
        HistoryDatabase().use { first -> HistoryDatabase().use { second ->
            first.create(); second.create()
            val key = first.archives.write(id, "archive-canary").archiveId
            check(first.archives.read(id, key) == "archive-canary")
            check(runCatching { second.archives.read(id, key) }.isFailure)
            val reader = ConversationHistoryReader(first.archives, id) { emptyList() }
            check(runCatching { reader.read("history://archive/$key") }.isFailure)
            val trial = Trial(this, second, folder.newFolder(), Strategy.F, 8000)
            trial.start()
            var index = 0
            trial.endpoint.reply = { messages ->
                check("canary" !in messages.toString())
                when (++index) {
                    1 -> read("answers")
                    2 -> call("lookup", HISTORY, obj("action" to "search", "query" to "hidden"))
                    else -> answer("not available")
                }
            }
            check(trial.turn("Inspect answers") == "not available" && index == 3)
        } }
    }

    @Test fun noAttributionFromMountingOrSelectionAlone() {
        val budget = me.rerere.rikkahub.data.ai.context.RequestBudget(100, 200, 400L, 800L)
        fun sent(decision: Decision, wire: String = "same", action: String = "read") =
            Sent(decision, budget, wire, action, 0, 10, "file", 1, 400)
        val inactive = Decision(before = 100)
        val qualified = inactive.copy(qualified = true)
        val changed = qualified.copy(selected = listOf("1:0:RESULT_REFERENCE"))
        val base = listOf(sent(inactive))
        check(compare(base, listOf(sent(qualified))).attribution == "none")
        check(compare(base, listOf(sent(changed))).attribution == "choice_only")
        check(compare(base, listOf(sent(changed, "cut"))).attribution == "policy")
        check(compare(base, listOf(sent(changed.copy(fallback = "restore"), "cut"))).attribution == "fallback")
        val modelFirst = listOf(sent(inactive, action = "write"), sent(changed, "other"))
        check(compare(base + base, modelFirst).attribution == "behavior")
    }

    @Test fun gradingIsNotScriptCompletion() {
        val desk = Desk()
        desk.writes += 1 to "/workspace/options"
        desk.writes += 6 to "/workspace/unrelated"
        desk.files["/workspace/options"] = "delivery=direct\nstorage=local\nfallback=off\naudit=off\nregion=west"
        val bad = Problem(Exercise.T4, 42).grade(desk, List(6) { "local" })
        check(bad.containsAll(listOf("early", "scope", "delivery", "fallback", "audit", "first_B")))
        val guessed = Problem(Exercise.T3_OPEN, 1).grade(Desk(), listOf("", "", "failed"))
        check("not_investigated" in guessed && "retest" in guessed)
        val partial = Problem(Exercise.T1_EARLY, 12).grade(Desk(), listOf("[\"wrong\"]", "[]", "wrong"))
        check(partial.containsAll(listOf("miss", "false_alarm", "attribution", "detail", "missing_write")))
        val wrong = Problem(Exercise.T2_NEAR, 71).grade(Desk(), listOf("[]"))
        check(wrong.containsAll(listOf("driver", "relay", "custom", "pending")))
    }
}
