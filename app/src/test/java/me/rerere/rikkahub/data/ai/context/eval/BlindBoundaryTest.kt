package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.core.ToolFailure
import me.rerere.rikkahub.data.repository.HistoryDatabase
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BlindBoundaryTest {
    @get:Rule val folder = TemporaryFolder()
    private val path = "/workspace/src/Example.kt"
    private val note = "/workspace/test/ExampleTest.kt"
    private val source = Snapshot(mapOf(path to "one\ntwo\n", note to "readonly"), setOf(path))

    @Test fun onlyPublicFilesAndAtomicEdits() = runTest {
        val desk = Desk(source)
        val tools = desk.tools.associateBy { it.name }
        check(tools.keys == setOf(READ, WRITE, LIST, SEARCH, EDIT))
        for (p in listOf("/etc/hosts", "/workspace/../hosts", "/workspace/.git/config", "/workspace/hidden.kt",
            "/workspace/trial1/changes.json", "/workspace/src/../../.git/HEAD")) {
            for (tool in listOf(READ, WRITE, EDIT)) {
                val args = obj("path" to p, "text" to "test", "old_text" to "one", "new_text" to "x")
                check(runCatching { tools.getValue(tool).execute(args) }.isFailure)
            }
        }
        check(runCatching { tools.getValue(WRITE).execute(obj("path" to note, "text" to "changed")) }.isFailure)
        val first = obj("old_text" to "one", "new_text" to "three")
        val second = obj("old_text" to "missing", "new_text" to "four")
        fun batch(edit: JsonObject) = buildJsonObject { put("path", path); putJsonArray("edits") { add(first); add(edit) } }
        check(runCatching { tools.getValue(EDIT).execute(batch(second)) }.isFailure)
        check(source.changes(desk).isEmpty() && desk.writes.isEmpty())
        check(tools.getValue(EDIT).execute(batch(obj("old_text" to "three", "new_text" to "five"))).isNotEmpty())
        check(source.changes(desk) == obj(path to "five\ntwo\n") && source.changes(Desk(source)).isEmpty())
        val match = tools.getValue(SEARCH).execute(buildJsonObject { put("query", "FIVE"); put("ignore_case", true) })
        check("Example.kt" in match.toString() && "ExampleTest.kt" !in match.toString())
        val page = tools.getValue(LIST).execute(obj("path" to "/workspace/src"))
        check("Example.kt" in page.toString() && "ExampleTest.kt" !in page.toString())
        check(runCatching { Snapshot.load("{}".toByteArray()) }.isFailure)
    }

    @Test fun pageProbeCountsOverlapAndVersionChangesWithoutRecordingPaths() = runTest {
        val desk = Desk(source)
        val read = desk.tools.single { it.name == READ }
        suspend fun page(first: Int, count: Int) {
            val result = read.execute(buildJsonObject {
                put("path", path); put("offset", first); put("limit", count)
            }).single() as UIMessagePart.Text
            desk.observePage(result.text)
        }
        page(1, 1); page(2, 1) // normal pagination
        check(desk.readLines == 2L && desk.newLines == 2L && desk.repeatPages == 0)
        page(1, 2) // new page boundary, no new lines
        check(desk.readLines == 4L && desk.newLines == 2L && desk.repeatPages == 0)
        desk.save(path, desk.files.getValue(path), true)
        page(1, 1); page(3, 1)
        check(desk.repeatPages == 1 && desk.emptyPages == 1 && desk.newLines == 2L)
        desk.save(path, "one\nchanged\nthree", true)
        page(1, 2); page(2, 2)
        check(desk.readLines == 9L && desk.newLines == 5L && desk.repeatPages == 1)
        check(Desk(source).newLines == 0L)
    }

    @Test fun invalidScopeIsNotAnEmptySearch() = runTest {
        val desk = Desk(source)
        val tools = desk.tools.associateBy { it.name }
        for (tool in listOf(SEARCH, LIST)) for (invalid in listOf(path, "/workspace/no-such-dir")) {
            val args = if (tool == SEARCH) obj("path" to invalid, "query" to "one") else obj("path" to invalid)
            val failure = runCatching { tools.getValue(tool).execute(args) }.exceptionOrNull()
            check(failure is ToolFailure && invalid !in failure.hint)
        }
        check(desk.fileAsDir == 2 && desk.missingDir == 2)
        suspend fun search(args: JsonObject): JsonObject {
            val output = tools.getValue(SEARCH).execute(args).single() as UIMessagePart.Text
            return Json.parseToJsonElement(output.text).jsonObject
        }
        check(search(obj("query" to "missing")).string("searchedFiles") == "2")
        check(search(obj("query" to "missing", "path" to "/workspace/src/")).string("searchedFiles") == "1")
        check(search(obj("query" to "one", "name" to "*.kt")).string("searchedFiles") == "0")
        val hit = search(obj("query" to "one", "name" to "example.KT", "path" to "/workspace/src"))
        check("hint" !in hit && hit.getValue("results").jsonArray.single().jsonObject.string("path") == path)
    }

    @Test fun responsesStopsBeforeAnotherRequestOnBadEvidence() = runTest {
        val profile = Profile.ASTRA
        val ok = responsesFixture(answer("done"), 1, 2000, 40, 100)
        val invalid = listOf(
            JsonObject(ok + ("status" to JsonPrimitive("incomplete"))),
            JsonObject(ok + ("model" to JsonPrimitive("different-model"))),
            JsonObject(ok - "usage"),
            responsesFixture(answer("bad cache"), 1, 2000, 40, 2001),
            responsesFixture(answer("bad reasoning"), 1, 2000, 10, 0),
            responsesFixture(call("unexpected", "workspace_shell", obj()), 1, 2000, 40, 100),
        )
        for (response in invalid) HistoryDatabase().use { db ->
            db.create()
            val funds = profile.allowance()
            var posts = 0
            val trial = Trial(this, db, folder.newFolder(), Strategy.F, 64000, funds = funds,
                profile = profile, snapshot = source, exchange = { posts++; response.toString() })
            trial.start()
            check(runCatching { trial.turn("Check the source") }.isFailure)
            check(posts == 1 && funds.attempts == 1 && funds.pending > 0 && trial.desk.writes.isEmpty())
        }
    }

    /** Same final three accepted search groups, three different fourth responses, one changed-query control. */
    @Test fun rejectedGroupDoesNotMasqueradeAsLastParsedGroup() = runTest {
        val profile = Profile.DEEPSEEK
        for (failure in listOf(ExitCheck.CALL_IDS, ExitCheck.TOOL_ARGUMENTS, null)) {
            HistoryDatabase().use { db ->
                db.create()
                val log = folder.newFile()
                val funds = profile.allowance()
                val trial = Trial(this, db, folder.newFolder(), Strategy.F, 64000, funds = funds,
                    profile = profile, snapshot = source, progress = Progress(log, 1))
                var posts = 0
                trial.endpoint.reply = {
                    val n = ++posts
                    if (n == 5) answer("done") else together((1..3).map { i ->
                        val query = if (n == 4 && failure == null && i == 1) "changed" else "sensitive-query-$i"
                        val id = if (n == 4 && failure == ExitCheck.CALL_IDS) "same-id" else "call-$n-$i"
                        val message = call(id, SEARCH, obj("query" to query))
                        if (n == 4 && failure == ExitCheck.TOOL_ARGUMENTS && i == 1) {
                            val item = message.getValue("tool_calls").jsonArray.single().jsonObject
                            val broken = obj("name" to SEARCH, "arguments" to "{bad-private-input")
                            JsonObject(message + ("tool_calls" to JsonArray(listOf(JsonObject(item + ("function" to broken))))))
                        } else message
                    })
                }
                trial.start()
                val result = runCatching { trial.turn("Find the requested terms") }
                val rows = log.readLines().map { Json.parseToJsonElement(it).jsonObject }
                val adopted = rows.filter { it.string("phase") == "ADOPTED" }
                check(adopted.take(3).all { it.string("lastOp") == "find+find+find" })
                val prepared = rows.filter { it.string("phase") == "PREPARED" }
                check(prepared.map { it.string("plannedAttempt").toInt() } == (1..posts).toList())
                check(prepared.all { it.string("actual") == "F" && it.string("selectedCount") == "0" })
                if (failure == null) {
                    check(result.getOrThrow() == "done" && posts == 5 && adopted.size == 5)
                    trial.finish()
                } else {
                    check(result.isFailure && posts == 4 && funds.pending > 0 && adopted.size == 3)
                    val last = rows.last()
                    check(last.string("phase") == "TURN_FAILED" && last.string("failedCheck") == failure.name)
                    check(last.string("adopted") == "3" && last.string("responses") == "3" && last.string("pending") == "true")
                }
                check(listOf("sensitive", "private-input", "call-", "same-id", "changed", "/workspace", "arguments")
                    .none { it in log.readText() })
            }
        }
    }

    @Test fun emptySearchLoopGetsOneExtraHintWithoutReexecution() = runTest {
        for (changeAt in listOf(5, 6, 0)) HistoryDatabase().use { db ->
            db.create()
            val log = folder.newFile()
            val profile = Profile.DEEPSEEK
            val trial = Trial(this, db, folder.newFolder(), Strategy.F, 64000, profile = profile, snapshot = source,
                funds = profile.allowance(), progress = Progress(log, 1))
            var n = 0
            trial.endpoint.reply = { messages ->
                n++
                if (n == 5) check("$LOOP_HINT [notice 1]" in messages.toString())
                if (n == 6 && changeAt != 5) check("$LOOP_HINT [notice 2]" in messages.toString())
                check(n <= 7)
                if (n == changeAt + 1 && changeAt != 0) answer("done") else together((1..3).map { i ->
                    val query = if (n == changeAt && i == 1) "one" else "private-$i"
                    call("id-$n-$i", SEARCH, obj("query" to query))
                })
            }
            trial.start()
            val result = runCatching { trial.turn("Find terms") }
            val events = log.readLines().map { Json.parseToJsonElement(it).jsonObject }
            val adopted = events.filter { it.string("phase") == "ADOPTED" }
            check(adopted[3].string("redirect") == "REPEAT_PERIOD_1" && adopted[3].string("sameGroup") == "true")
            val after = events.single { it.string("plannedAttempt") == "5" }
            check(after.string("searches") == "9" && after.string("emptySearches") == "9" && after.string("repeatSearches") == "6")
            check(after.string("toolErrors") == "3" && "private" !in log.readText())
            check(adopted[4].string("checkedHint") == "1" && adopted[4].string("hintOnWire") == "true")
            if (changeAt == 0) {
                check(result.isFailure && n == 6 && trial.endpoint.failedCheck == ExitCheck.REPEAT_PERIOD_1)
                check(events.last().string("checkedHint") == "2" && events.last().string("hintOnWire") == "true")
                check(trial.desk.searches == 9)
            } else {
                check(result.getOrThrow() == "done" && n == changeAt + 1)
                check(adopted.last().string("hintOnWire") == "false") // old hints still present do not count
                check(trial.desk.searches == 12)
                trial.finish()
            }
        }
        val guard = LoopGuard(redirectReads = true)
        val write = obj("name" to EDIT, "arguments" to "{}")
        repeat(3) { guard.checkGroup(listOf(write)) }
        check(runCatching { guard.checkGroup(listOf(write)) }.isFailure && guard.redirect == null)
    }

    @Test fun noImplicitModelMapping() {
        check(Profile.DEEPSEEK.accepts("deepseek-v4.1-flash") && !Profile.DEEPSEEK.accepts(Profile.ASTRA.model))
        check(Profile.ASTRA.accepts(Profile.ASTRA.model) && !Profile.ASTRA.accepts("other"))
        check(Profile.ASTRA.url == "https://aihub.dog/v1/responses")
        check(Profile.DEEPSEEK.url == "https://api.deepseek.com/chat/completions")
    }

    @Test fun controlsArePerTrialNotACumulativeTokenBudget() {
        for (profile in listOf(Profile.ASTRA, Profile.DEEPSEEK)) {
            val funds = profile.allowance()
            repeat(160) {
                funds.reserve(3_000_000, 900_000, profile.cap)
                funds.settle(900_000, 30000)
            }
            check(funds.reserved == 144_000_000L && funds.generated == 4_800_000L)
            check(runCatching { funds.reserve(1000, 150, profile.cap) }.isFailure)
        }
        val guard = LoopGuard()
        val one = obj("name" to READ, "arguments" to obj("path" to path).toString())
        repeat(3) { guard.checkGroup(listOf(one)) }
        check(runCatching { guard.checkGroup(listOf(one)) }.isFailure)
        check(runCatching { LoopGuard().checkGroup(List(8) { one }) }.isFailure)
    }
}
