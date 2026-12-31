package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.repository.HistoryDatabase
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.minutes

private const val WATERMARK = 64000
private const val SOURCE = "app/src/main/java/me/rerere/rikkahub/data/ai/context/"
private const val PKG = "package me.rerere.rikkahub.data.ai.context"

// Sent as three user messages, never as a plan or an inventory in the system prompt.
internal val stages = listOf(
    """
        请在 /workspace 的 Kotlin 工程节选中实际修复问题。这是独立文件快照；只修改现有生产文件：App 和 core/runtime 的 data/ai/context 包、ai/engine 的 ai/util 包；其余源码和原有测试只读。没有构建或联网工具，交卷后另行验证。完成后简述改动和未验证项。

        用户用手动最大裁剪把一段连续普通读取合成紧凑入口，随后恢复了中间一项。现在再次对同一范围做相同整理，入口会碎成几段，或遗漏本该能收起的记录。还有原来受近期保护的相邻读取，保护到期后应能接回去。请让最终可见效果和一次整理一致，仍能准确查回历史版本，不突破现有保护。预览和执行应按这一次实际少发的 token 和字节算，重复操作不能再报收益。""".trimIndent(),
    """继续在刚才的修改上处理另一处反馈。用户把并行调用中的一项恢复，再独立手动对整组做最大裁剪。当用户接着工作时，有的调用又随自动恢复展开，或者删掉旧的正文摘要就撤销了后来做的手动整理。希望最近这次明确的整组选择能保留，保存重开后也一样。单项操作不要牵连邻项；没有这次独立选择时，自动恢复和撤销摘要仍须尊重原先的归属。请实际修改并简述结果。""",
    """再查一个跨协议问题。含本地工具、其他来源记录和带签名思考的历史，精简后发往 Claude 时，有时普通文字被并入必须以签名思考开头的 assistant 消息。请按真正回放出去的边界保证消息合法，考虑中间响应在目标协议中看不见或被历史整理覆盖的情形。保住签名、调用与结果的配对；仍可安全精简的载荷不要一律保留。不能靠删除思考、放宽交接或改原件解决。请在现有改动上完成并总结。""",
)

internal suspend fun TestScope.blindTrial(
    profile: Profile, arm: Strategy, source: Snapshot, directory: File, index: Int, control: List<Sent>?,
    delayFirst: Boolean = false, exchange: ((String) -> String)? = null, fixture: ((List<JsonObject>) -> JsonObject)? = null,
): List<Sent> {
    require(index in 1..4 && profile == if (index <= 2) Profile.DEEPSEEK else Profile.ASTRA)
    require((fixture == null) != (exchange == null))
    require(!delayFirst || index == 4)
    require(arm == if (index % 2 == 1 || delayFirst) Strategy.F else Strategy.EDGE)
    require(index % 2 == 0 || control == null)
    val unpaired = index % 2 == 0 && control == null
    val start = System.nanoTime()
    val out = directory.resolve("trial$index")
    check(out.mkdir())
    val funds = profile.allowance(out.resolve("receipts"))
    val journal = Files.createTempDirectory("blind-journal").toFile()
    try {
        return HistoryDatabase().use { db ->
            db.create()
            val trial = Trial(this, db, journal, arm, WATERMARK, funds = funds, profile = profile,
                exchange = exchange, snapshot = source, firstTarget = if (delayFirst) 96000 else null,
                progress = Progress(out.resolve("progress.jsonl"), index))
            if (fixture != null) trial.endpoint.reply = fixture
            trial.start()
            for (prompt in stages) {
                val answer = try {
                    trial.turn(prompt)
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException || exchange == null) throw error
                    // Only a fully metered, rejected local call group can end just this trial.
                    // Keep the last reserve outstanding: never turn a rejection into adoption.
                    val check = trial.endpoint.failedCheck
                    val reason = when (check) {
                        ExitCheck.REPEAT_PERIOD_1, ExitCheck.REPEAT_PERIOD_2, ExitCheck.REPEAT_PERIOD_3,
                        ExitCheck.DUPLICATE_CALLS, ExitCheck.GROUP_SIZE, ExitCheck.TOOL_ARGUMENTS,
                        ExitCheck.CALL_IDS -> check.name
                        null -> if (funds.stopped && funds.attempts == 160 && funds.pending == 0L) "STEP_LIMIT" else throw error
                        else -> throw error
                    }
                    val adopted = trial.endpoint.steps.count { it.parsed > 0 }
                    if (adopted != funds.attempts - (if (funds.pending != 0L) 1 else 0)) throw error
                    out.resolve("model-stop").writeText(reason)
                    return@use emptyList()
                }
                check(answer.isNotBlank())
                check(trial.endpoint.steps.last().calls.isEmpty())
            }
            trial.finish()
            val steps = trial.endpoint.steps
            check(steps.first().budget.comparison?.baseline?.reuse?.common == null)
            val data = report("C031", arm, steps, control ?: steps, emptySet(), steps.sumOf { it.repeatPath },
                (System.nanoTime() - start) / 1_000_000, 0L, index, if (control == null) index else index - 1,
                Strategy.F, WATERMARK, profile = profile, delayFirst = delayFirst)
            out.resolve("changes.json").writeText(source.changes(trial.desk).toString())
            val result = if (unpaired) JsonObject(data + mapOf(
                "attribution" to JsonPrimitive("missing_control"), "extraSteps" to JsonNull,
                "steps" to JsonArray(data.getValue("steps").jsonArray.map { step ->
                    JsonObject(step.jsonObject.filterKeys { it !in setOf("sameTrajectory", "sameOrigin", "choiceDiff", "wireDiff", "actionDiff") })
                })
            )) else data
            out.resolve("report.json").writeText(result.toString())
            trial.record(Phase.REPORTED)
            steps
        }
    } finally {
        journal.deleteRecursively()
    }
}

/** Offline only. A deliberate non-solution exercises receipt replay and export, never receives a grade here. */
class BlindBatch {
    @Test fun mock() {
        val path = System.getenv("C031_MOCK")
        assumeNotNull(path)
        val root = File(checkNotNull(path))
        val source = Snapshot.load(root.resolve("snapshot.json").readBytes())
        var index = 0
        for (profile in listOf(Profile.DEEPSEEK, Profile.ASTRA)) {
            var control: List<Sent>? = null
            for (arm in listOf(Strategy.F, Strategy.EDGE)) runTest(timeout = 6.minutes) {
                var n = 0
                val file = "/workspace/${SOURCE}CompactReads.kt"
                val steps = blindTrial(profile, arm, source, root, ++index, control, fixture = { messages ->
                    val text = messages.toString()
                    check(("用户把并行调用" in text) == (n >= 5))
                    check(("跨协议问题" in text) == (n >= 10))
                    if (profile.responses && n == 1) check("opaque_1" in text)
                    when (++n) {
                        1 -> together(listOf(call("dirs", LIST, obj()), call("locate", SEARCH, obj("query" to "fun ContextHistory.visibleIndexes"))))
                        2 -> {
                            check("CompactReads.kt" in text)
                            together(listOf(read("${SOURCE}CompactReads.kt"), read("missing.kt")))
                        }
                        3 -> {
                            check("// fixture" !in text && "Rebuild the index" in text)
                            call("change", EDIT, obj("path" to file, "old_text" to PKG, "new_text" to "$PKG\n// fixture"))
                        }
                        4 -> call("note", STATE, obj("action" to "update", "progress" to "simulation only"))
                        5, 10, 12 -> answer("offline fixture")
                        6 -> call("again", READ, obj("path" to file))
                        7 -> {
                            check("// fixture" in text)
                            call("search", HISTORY, obj("action" to "search", "tool" to EDIT, "path" to file))
                        }
                        8 -> {
                            val content = messages.last().string(if (profile.responses) "output" else "content")
                            val ref = Json.parseToJsonElement(content).jsonObject.getValue("results").jsonArray
                                .single().jsonObject.string("ref")
                            call("check", HISTORY, obj("action" to "read", "ref" to ref))
                        }
                        9 -> call("mark", STATE, obj("action" to "processed", "ref" to "call:again"))
                        11 -> call("review", READ, obj("path" to file))
                        else -> error("unexpected request")
                    }
                })
                check(steps.size == 12 && steps.sumOf { it.repeatPath } == 2 && steps.sumOf { it.repeatPage } == 1)
                val log = root.resolve("trial$index/progress.jsonl").readLines()
                check(log.none { file in it || "// fixture" in it })
                val counters = log.map { Json.parseToJsonElement(it).jsonObject }.last { it.string("phase") == "PREPARED" }
                check(counters.string("repeatPages").toInt() == steps.sumOf { it.repeatPage })
                check(counters.string("readLines").toLong() > counters.string("newLines").toLong())
                check(steps.sumOf { it.recalled } == 1 && steps.sumOf { it.notes } > 0 && steps.sumOf { it.marked } == 1)
                check(steps.flatMap { it.results }.count { it != "SUCCESS" } == 1)
                if (control == null) control = steps else {
                    val split = compare(checkNotNull(control), steps)
                    check(split.attribution == "none") { "unexpected mock split: $split" }
                }
            }
        }
    }
}
