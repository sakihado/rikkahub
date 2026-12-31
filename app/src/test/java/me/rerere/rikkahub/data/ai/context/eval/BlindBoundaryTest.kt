package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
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
