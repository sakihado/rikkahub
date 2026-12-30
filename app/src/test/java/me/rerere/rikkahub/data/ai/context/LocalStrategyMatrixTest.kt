package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.ai.context.ContextBaselineWorkloads as C01
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.minutes

/** C07.1A: the C01 workload, not its old TRIM_ONLY comparator. Both choices go through SMART. */
class LocalStrategyMatrixTest : LocalStrategyReplay() {
    private enum class Arm(val keep: Int, val resource: ResourcePolicy) {
        F8(8, Watermark), C8(8, WorkloadPolicy), FA(0, Watermark), CA(0, WorkloadPolicy), OFF(8, WorkloadPolicy),
    }

    private enum class Need(val id: String, val evidence: String) {
        EARLY("backlog-1", "backlog-log-1: metric=ok"),
        EDGE_8("recent-24-a", "recent-file-24-a: metric=ok"),
        EDGE_A("recent-29-a", "recent-file-29-a: metric=ok"),
    }

    @Test fun backlog() = runTest(timeout = 4.minutes) { compare(C01.longLoopWithBacklog()) }
    @Test fun sliding() = runTest(timeout = 4.minutes) { compare(C01.longLoopSlidingOneBatchPerStep()) }

    private suspend fun compare(task: C01.LongLoopWorkload) {
        val off = replay(task, Arm.OFF)
        val stopped = replay(task, Arm.OFF, cap = 300_000)
        check(stopped.size < off.size && stopped.map { it.input } == off.take(stopped.size).map { it.input })
        val arms = Arm.entries - Arm.OFF
        val unknown = arms.associateWith { replay(task, it) }
        // Planning starts from the same outbound request. Both rows must actually face a
        // different pool at the first pressure, not just different configuration labels.
        check(unknown.values.all { it.first().wire == off.first().wire && it.first().removed.isEmpty() })
        val fixed = checkNotNull(unknown.getValue(Arm.F8)[1].groups)
        val adaptive = checkNotNull(unknown.getValue(Arm.FA)[1].groups)
        check(fixed.isNotEmpty() && adaptive.size == fixed.size + 5 && adaptive.containsAll(fixed))

        fun split(label: String, left: List<Step>, right: List<Step>, sameProtection: Boolean = false) {
            val first = left.indices.firstOrNull { left[it].wire != right[it].wire }
            if (first != null) {
                val a = left[first]
                val b = right[first]
                assertEquals(a.before, b.before)
                if (sameProtection && a.groups != null && b.groups != null) assertEquals(a.groups, b.groups)
                println("split $label ${a.decision()} vs ${b.decision()}")
            } else println("split $label none")
        }
        for (quote in Quote.entries) {
            val runs = if (quote == Quote.UNKNOWN) unknown else arms.associateWith { replay(task, it, quote) }
            for ((left, right) in listOf(Arm.F8 to Arm.C8, Arm.FA to Arm.CA, Arm.F8 to Arm.FA, Arm.C8 to Arm.CA)) {
                val a = runs.getValue(left)
                val b = runs.getValue(right)
                if (quote == Quote.UNKNOWN && left.keep == right.keep) {
                    assertEquals(a[1].groups, b[1].groups)
                }
                split("$quote $left/$right", a, b, left.keep == right.keep)
            }
            if (quote != Quote.UNKNOWN) for (arm in arms) {
                val a = unknown.getValue(arm)
                val b = runs.getValue(arm)
                if (arm.resource === Watermark) assertEquals(a.map { it.wire }, b.map { it.wire })
                else split("$arm UNKNOWN/$quote", a, b, true)
            }
        }
        // Bridge to the original report convention without changing the policy or dispatch path.
        for (arm in arms) {
            val coarse = replay(task, arm, coarse = true)
            split("$arm UNKNOWN/C01", unknown.getValue(arm), coarse, true)
            if (arm.resource === Watermark) assertEquals(unknown.getValue(arm).map { it.wire }, coarse.map { it.wire })
        }
        if (task.name != "long_loop_backlog") return
        for (need in Need.entries) {
            for (arm in arms) {
                val run = replay(task, arm, need = need)
                val noRead = unknown.getValue(arm)
                assertEquals(noRead.take(2).map { it.wire }, run.take(2).map { it.wire })
                val missing = need.id in noRead[1].removed
                assertEquals(noRead.size + if (missing) 1 else 0, run.size)
                if (!missing) assertEquals(noRead.map { it.wire }, run.map { it.wire })
                else check(run[2].business == 2)
            }
        }
    }

    private suspend fun replay(
        task: C01.LongLoopWorkload, arm: Arm, quote: Quote = Quote.UNKNOWN,
        need: Need? = null, cap: Int = 400_000, coarse: Boolean = false,
    ): List<Step> = simulate(
        task, "$arm ${if (coarse) "C01" else quote.name} ${need ?: "-"}", arm.keep, arm.resource,
        quote, cap, coarse, enabled = arm != Arm.OFF,
        probes = listOfNotNull(need?.let { Probe(2, it.id, it.evidence) }),
    )
}
