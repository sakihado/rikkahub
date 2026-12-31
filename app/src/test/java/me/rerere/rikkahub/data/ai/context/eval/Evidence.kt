package me.rerere.rikkahub.data.ai.context.eval

import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.context.SelectionOutcome
import me.rerere.rikkahub.data.ai.context.fingerprint

/** Only collapse fresh opaque handles. Preserve order, multiplicity, linkage, tool IDs and content. */
internal class Handles {
    private val issued = mutableMapOf<String, Int>()
    private val handle = Regex("[matp]:[0-9a-f]{20}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    fun digest(s: String) = fingerprint(handle.replace(s) { "#${issued.getOrPut(it.value) { issued.size }}" })
}

internal data class Evidence(
    val firstChoice: Int?, val firstWire: Int?, val firstAction: Int?, val attribution: String,
)

private fun differentChoice(a: Sent, b: Sent) = a.decision.selected != b.decision.selected ||
    (a.decision.outcome == SelectionOutcome.DEFERRED) != (b.decision.outcome == SelectionOutcome.DEFERRED)

/** A different reason, projected saving, or retest is not itself a different selection or POST.
 * Once model actions differ we no longer have the same input trajectory. */
internal fun compare(control: List<Sent>, tested: List<Sent>): Evidence {
    val common = control.zip(tested)
    fun first(test: (Sent, Sent) -> Boolean) = common.indexOfFirst { test(it.first, it.second) }
        .takeIf { it >= 0 }?.plus(1)
    val action = first { a, b -> a.action != b.action }
    val choice = first(::differentChoice)
    val wire = first { a, b -> a.wire != b.wire }
    val origin = when {
        action != null && (wire == null || action < wire) -> "behavior"
        wire == null && tested.size != control.size -> "length"
        wire == null -> if (choice == null) "none" else "choice_only"
        choice == null || choice > wire -> "unexplained"
        listOf(control, tested).any { it[choice - 1].decision.fallback.isNotEmpty() || it[wire - 1].decision.fallback.isNotEmpty() } -> "fallback"
        control[choice - 1].decision.before != tested[choice - 1].decision.before -> "different_input"
        !tested[choice - 1].decision.qualified -> "unqualified"
        choice != wire -> "delayed"
        else -> "policy"
    }
    return Evidence(choice, wire, action, origin)
}

/** Only synthetic coordinates, closed status codes, counters and digests cross the report boundary. */
internal fun report(
    task: String, arm: Strategy, steps: List<Sent>, base: List<Sent>, failures: Set<String>,
    rereads: Int, millis: Long, heap: Long, ordinal: Int? = null, against: Int? = null,
    control: Strategy, watermark: Int, keep: Int = 0, profile: Profile = Profile.LEGACY, delayFirst: Boolean = false,
): JsonObject = buildJsonObject {
    val split = compare(base, steps)
    val target = watermark.takeIf { it > 0 }
    val total = steps.sumOf { it.parsed }
    val hits = steps.sumOf { it.hit }
    put("task", task); put("arm", if (delayFirst) "F96_FIRST" else arm.name); put("against", control.name)
    if (ordinal != null) {
        put("trial", ordinal); put("againstTrial", against)
    }
    put("model", profile.model); put("target", target); put("keep", keep)
    if (profile == Profile.LEGACY) {
        put("seed", SEED)
        put("status", if (failures.isEmpty()) "pass" else "task_failed")
    } else {
        put("status", "submitted") // never infer quality from completing the dialogue
        put("snapshot", SNAPSHOT); put("targetPercent", 75); put("outputCap", profile.cap)
        put("protocol", if (profile.responses) "responses" else "chat_completions")
        put("effort", if (profile.responses) "xhigh" else "off")
        put("returnedModel", steps.first().returnedModel)
        put("modelSteps", steps.size); put("calls", steps.sumOf { it.calls.size })
        put("toolFailures", steps.sumOf { step -> step.results.count { it != "SUCCESS" } })
        put("notes", steps.sumOf { it.notes }); put("marked", steps.sumOf { it.marked })
        put("reasoning", steps.takeIf { it.all { s -> s.reasoning != null } }?.sumOf { it.reasoning!! })
        put("actualCost", JsonNull)
    }
    putJsonArray("failures") { failures.forEach { add(it) } }
    put("ms", millis)
    if (profile == Profile.LEGACY) put("heapDelta", heap)
    put("input", total); put("output", steps.sumOf { it.output }); put("hits", hits); put("misses", total - hits)
    put("fileRechecks", rereads); put("reads", steps.sumOf { it.recalled })
    put("markOutput", steps.filter { it.marked > 0 }.sumOf { it.output })
    put("extraSteps", steps.size - base.size)
    put("qualified", steps.count { it.decision.qualified }); put("fallback", steps.count { it.decision.fallback.isNotEmpty() })
    put("choice", split.firstChoice); put("wire", split.firstWire); put("action", split.firstAction)
    put("attribution", when {
        delayFirst -> split.attribution
        ordinal != against && arm == control -> "repeat"
        arm == control -> "control"
        arm == Strategy.OFF -> "disabled"
        else -> split.attribution
    })
    putJsonArray("steps") {
        steps.forEachIndexed { i, step -> addJsonObject {
            val d = step.decision
            val b = step.budget
            val c = checkNotNull(b.comparison)
            val paired = base.getOrNull(i)
            put("turn", step.round); put("actual", if (d.fallback.isEmpty()) arm.name else Strategy.C06.name)
            put("fallback", d.fallback); put("qualified", d.qualified); put("before", d.before)
            put("groups", d.groups); put("pool", d.pool); put("intentSignals", d.intentSignals)
            put("outcome", d.outcome.name); put("why", d.why); put("selected", d.selected.joinToString(","))
            val comparable = paired != null && (split.firstAction == null || i < split.firstAction)
            put("sameTrajectory", comparable)
            put("sameOrigin", comparable && (split.firstWire == null || i < split.firstWire))
            put("choiceDiff", paired?.let { differentChoice(it, step) }); put("wireDiff", paired?.let { it.wire != step.wire })
            put("post", step.wire); put("bytes", step.bytes); put("op", step.operation)
            if (profile != Profile.LEGACY) {
                put("firstCutHeld", step.decision.delayed)
                put("calls", step.calls.size); put("exchangeMs", step.exchangeMs); put("reasoning", step.reasoning)
                putJsonArray("results") { step.results.forEach { add(it) } }
                put("repeatPath", step.repeatPath); put("repeatPage", step.repeatPage)
            }
            if (ordinal != null) put("actionDigest", step.action)
            put("actionDiff", paired?.let { it.action != step.action })
            put("local", b.localTokens); put("estimate", b.inputTokens); put("input", step.parsed)
            put("output", step.output); put("hit", step.hit); put("coverage", step.coverage)
            put("excess", target?.let { (step.parsed - it).coerceAtLeast(0) })
            put("rolling", step.rolling); put("consecutive", step.consecutive)
            put("p0", c.baseline.reuse.common); put("p1", c.selected.reuse.common); put("rewrite", c.additionalRewrite)
            put("notes", step.notes); put("marked", step.marked); put("recalled", step.recalled)
            put("projections", step.projections); put("prepareMs", step.ms)
        } }
    }
}
