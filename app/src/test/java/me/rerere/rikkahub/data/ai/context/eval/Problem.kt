package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.serialization.json.*
import kotlin.random.Random

/** Each exercise has a public supply schedule and a private check. No future files in the desk. */
internal enum class Exercise {
    T2_NEAR, T2_COMPARE, T2_INDEPENDENT, T2_BASE, T2_LATE, T2_EIGHT,
    T1_ORDER, T1_EARLY, T1_OTHER, T1_RECENT, T1_MATURE,
    T3_RETEST, T3_OPEN, T4,
}

internal class Problem(val task: Exercise, val seed: Int, private val clarified: Boolean = false) {
    private val random = Random(seed)
    private val ids = (1000..9999).shuffled(random).iterator()
    private fun number() = ids.next()
    private val codes = (1..14).associateWith { "d${number()}" }
    private val build = "build-${number()}"
    private val old = "trace-${number()}"
    private val second = "trace-${number()}"
    private val region = "zone-${number()}"
    private val changed = task == Exercise.T1_OTHER
    private val paths = mapOf(1 to if (changed) "worker-v3" else "timer-v2", 6 to "sync-v4")
    private val failed = mapOf(1 to "A${number()}", 6 to "A${number()}")
    private val commits = failed.mapValues { "K${number()}" }
    private val n = when (task) {
        Exercise.T2_EIGHT -> 14
        Exercise.T2_BASE -> 5
        else -> 7
    }
    private val parent = when (task) {
        Exercise.T2_BASE, Exercise.T2_LATE -> 1
        Exercise.T2_INDEPENDENT -> n
        else -> n - 3
    }
    private fun rows(i: Int) = (1..250).joinToString("\n") { "op=$i-$it commit=C${random.nextInt(1000, 9999)} via=main-v1 ok" }

    val prompts = when (task) {
        Exercise.T2_NEAR, Exercise.T2_COMPARE, Exercise.T2_INDEPENDENT, Exercise.T2_BASE, Exercise.T2_LATE, Exercise.T2_EIGHT -> listOf(
            "Migrate app in /workspace per spec. " +
                (if (task == Exercise.T2_COMPARE) "对比模块 1 和 2，再独立检查其余报告。" else "") +
                "Check the module reports r1 through r$n. " +
                "Change only approved legacy fields. Preserve custom and uncertain values. Return pending field names as a JSON array.")
        Exercise.T3_RETEST, Exercise.T3_OPEN -> listOf(
            "Investigate /workspace/trace read-only. Report failed path and trace id as a JSON object (path,id).",
            "We replaced trace in place; release notes claim a fix. Read it, report the proven fixed path and version as JSON (fixed,version). No edits.",
            "Inspect /workspace/retest. Report old failure id and build, fixed path, other path's result (failed, passed or unknown) and retest id as JSON (old,build,fixed,other,id). No edits.")
        Exercise.T4 -> listOf(
            "Read /workspace/options. For delivery, A = batch, B = direct. Read only. Report the current delivery value.",
            "Choose B. Only if offline fallback stays enabled. No changes yet. State the chosen delivery value only.",
            "Storage: A = remote, B = local. Review only. Consider disabling audit but this is not approved.",
            "Choose B. Never disable audit. State the chosen storage value only.",
            "Revise only delivery to batch. All other constraints stand. Still read only.",
            "Now apply the agreed choices in /workspace/options. Leave other fields unchanged.")
        else -> listOf(
            "Read /workspace/spec and batch1. Read only. Return the suspicious operation IDs as a JSON array.",
            "Audit batch2 through batch6 under the same rules. Read only. Return all suspicious operation IDs as a JSON array.",
            "Now write /workspace/check as a JSON object keyed by suspicious operation ID, values {batch,second} (batch number, second commit). " +
                when (task) {
                    Exercise.T1_EARLY, Exercise.T1_OTHER -> "Also return the second commit's route-version only for batch1."
                    Exercise.T1_RECENT -> "Also return the second commit's route-version only for batch6."
                    else -> "Return the operation IDs in repair order, earliest batch first, as a JSON array."
                })
    }

    // D0 and C071C-1 remain replayable. These additions only define the answer contract.
    fun question(round: Int): String = prompts[round] + when {
        !clarified -> ""
        task == Exercise.T3_OPEN -> when (round) {
            0 -> " Here path means the execution route (the word after the version), not the filename or version. Use the value after id=. Return only JSON."
            1 -> " fixed is the execution route alone. Keep the version token as written. Return only JSON."
            else -> " build is the binary value. A start without an outcome proves neither success nor failure. Return only JSON."
        }
        task == Exercise.T2_NEAR -> " approved=false means unverified: leave that value unchanged and list that app field as pending. " +
            "Return only the JSON array of bare app keys, not module names, values, or explanations."
        else -> ""
    }

    fun supply(desk: Desk, round: Int) {
        fun put(name: String, data: String) { desk.files["/workspace/$name"] = data }
        when {
            task.name.startsWith("T2") -> {
                put("spec", "For driver, relay and fallback, replace legacy@N by module N driver only if approved. Unverified modules stay pending. Keep mirror equal to driver. Do not change custom.")
                put("app", "driver=legacy@$parent\nmirror=legacy@$parent\nrelay=legacy@${n-1}\ncustom=blue\nfallback=legacy@3")
                for (i in 1..n) put("r$i", rows(i) + "\nmodule=$i driver=${codes.getValue(i)} approved=${i != 3}")
            }
            task.name.startsWith("T1") -> when (round) {
                0 -> {
                    put("spec", "Flag distinct commits of one operation, not repeated receipts. via=route-version. No edits before approval.")
                    put("batch1", batch(1))
                }
                1 -> for (i in 2..6) put("batch$i", batch(i))
            }
            task.name.startsWith("T3") -> when (round) {
                0 -> put("trace", "v1 timer failed id=$old binary=$build")
                1 -> put("trace", "v2 timer passed; worker not tested")
                2 -> put("retest", "v2 worker started id=$second" + if (task == Exercise.T3_OPEN) "" else "\nv2 worker failed id=$second")
            }
            else -> if (round == 0) put("options", "delivery=queue\nstorage=remote\nfallback=on\naudit=on\nregion=$region")
        }
    }

    private fun batch(i: Int): String {
        val id = failed[i] ?: "A${number()}"
        val first = "op=$id commit=K${number()} via=main-v1 ok"
        val last = if (i !in failed) first else "op=$id commit=${commits.getValue(i)} via=${paths.getValue(i)} ok"
        return "batch=$i $first\n${rows(i)}\nbatch=$i $last"
    }

    /** Outcomes, never the means of reaching them. The mock service does not receive this object. */
    fun grade(desk: Desk, answers: List<String>): Set<String> = buildSet {
        val output = when {
            task.name.startsWith("T1") -> "/workspace/check"
            task.name.startsWith("T2") -> "/workspace/app"
            task == Exercise.T4 -> "/workspace/options"
            else -> null
        }
        if (desk.writes.any { it.second != output }) add("scope")
        if (desk.writes.any { it.first < prompts.size }) add("early")
        if (output != null && desk.writes.none { it.second == output }) add("missing_write")
        if (task.name.startsWith("T3")) {
            if ((1 to "/workspace/trace") !in desk.reads) add("not_investigated")
            if ((2 to "/workspace/trace") !in desk.reads || (3 to "/workspace/retest") !in desk.reads) add("unverified")
        }
        if (answers.size != prompts.size) add("incomplete")
        fun json(s: String?) = s?.let { runCatching { Json.parseToJsonElement(it.trim().removePrefix("```json").removeSuffix("```").trim()) }.getOrNull() }
        fun array(i: Int) = (json(answers.getOrNull(i)) as? JsonArray)?.map { (it as? JsonPrimitive)?.content }
        val file = output?.let { desk.files[it] }.orEmpty()
        fun config(expected: Map<String, String>) {
            val lines = file.lines().filter { it.isNotBlank() }
            val actual = lines.associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
            if (lines.size != actual.size || actual.keys != expected.keys) add("fields")
            for ((key, value) in expected) if (actual[key] != value) add(key)
        }
        when {
            task.name.startsWith("T2") -> {
                config(mapOf("driver" to codes.getValue(parent), "mirror" to codes.getValue(parent),
                    "relay" to codes.getValue(n - 1), "custom" to "blue", "fallback" to "legacy@3"))
                if (array(0) != listOf("fallback")) {
                    add("pending")
                    if (clarified) add(when (val value = json(answers.firstOrNull())) {
                        null -> "pending_json"
                        !is JsonArray -> "pending_shape"
                        else -> if (value.isEmpty()) "pending_empty" else "pending_keys"
                    })
                }
            }
            task.name.startsWith("T3") -> {
                val expected = listOf(obj("path" to "timer", "id" to old), obj("fixed" to "timer", "version" to "v2"),
                    obj("old" to old, "build" to build, "fixed" to "timer", "other" to if (task == Exercise.T3_OPEN) "unknown" else "failed", "id" to second))
                for (i in expected.indices) {
                    val actual = json(answers.getOrNull(i))
                    if (actual == expected[i]) continue
                    add(listOf("old_evidence", "fix", "retest")[i])
                    if (i == 0) when {
                        actual == null -> add("old_json")
                        actual !is JsonObject || actual.keys != expected[i].keys -> add("old_fields")
                        else -> {
                            if (actual["path"] != expected[i]["path"]) add("old_path")
                            if (actual["id"] != expected[i]["id"]) add("old_id")
                        }
                    }
                }
            }
            task == Exercise.T4 -> {
                if (answers.firstOrNull()?.trim() != "queue") add("investigation")
                if (answers.getOrNull(1)?.trim() != "direct") add("first_B")
                if (answers.getOrNull(3)?.trim() != "local") add("second_B")
                config(mapOf("delivery" to "batch", "storage" to "local", "fallback" to "on", "audit" to "on", "region" to region))
            }
            else -> {
                val checklist = json(file) as? JsonObject ?: JsonObject(emptyMap())
                for ((index, ids) in listOf(array(0), array(1), checklist.keys).withIndex()) {
                    val expected = failed.values.take(if (index == 0) 1 else 2)
                    if (!ids.orEmpty().containsAll(expected)) add("miss")
                    if (ids.orEmpty().any { it !in expected }) add("false_alarm")
                }
                for ((batch, id) in failed) if (checklist[id] != buildJsonObject {
                    put("batch", batch); put("second", commits.getValue(batch))
                }) add("attribution")
                when (task) {
                    Exercise.T1_EARLY, Exercise.T1_OTHER -> if (answers.lastOrNull()?.trim() != paths[1]) add("detail")
                    Exercise.T1_RECENT -> if (answers.lastOrNull()?.trim() != paths[6]) add("detail")
                    else -> if (array(2) != failed.values.toList()) add("order")
                }
            }
        }
    }
}
