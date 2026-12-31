package me.rerere.rikkahub.data.ai.context

import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.ai.context.ContextBaselineWorkloads as C01
import me.rerere.rikkahub.data.ai.context.ContextBaselineWorkloads.LongLoopWorkload
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.minutes

/** Same C01 originals, compiler, responses, durable context round-trip and exact history reads.
 * E is WorkloadPolicy itself. In particular, no experiment guard delegates to another policy. */
class ProductionSelectionTest : LocalStrategyReplay() {
    private val stock = C01.longLoopWithBacklog()
    private val sliding = C01.longLoopSlidingOneBatchPerStep()

    private suspend fun compare(
        task: LongLoopWorkload, label: String, keep: Int = 0, probes: List<Probe> = emptyList(),
        quote: Quote = Quote.UNKNOWN, missing: Boolean = false, switch: Int? = null,
    ): List<Step> {
        suspend fun run(name: String, policy: ResourcePolicy) = simulate(task, "E/$label $name", keep, policy,
            quote, probes = probes, missing = missing, switchAt = switch, switchModel = true)
        val result = run("production", WorkloadPolicy)
        for ((name, policy) in listOf("F" to Watermark, "C06" to FrozenC06)) {
            val other = run(name, policy)
            val split = result.zip(other).indexOfFirst { (a, b) -> a.wire != b.wire }
            if (split < 0) assertEquals(other.size, result.size) else {
                val a = result[split]
                val b = other[split]
                assertEquals(b.business, a.business)
                assertEquals(b.before, a.before)
                if (a.groups != null && b.groups != null) assertEquals(b.groups, a.groups)
                println("first $label $name ${b.decision()} vs ${a.decision()}")
            }
        }
        return result
    }

    @Test fun concentratedAndAdjacent() = runTest(timeout = 4.minutes) {
        val backlog = compare(stock, "backlog")
        assertEquals(1, backlog.count { it.removed.isNotEmpty() })
        check(backlog[1].input < 50_000 && "backlog-1" in backlog[1].removed)
        val pair = listOf("a", "b").map { Probe(2, "recent-29-$it", "recent-file-29-$it: metric=ok") }
        val parallel = compare(stock.copy(stepAdditions = stock.stepAdditions.take(8)), "parallel", probes = pair)
        assertEquals(8, parallel.size)
        assertEquals(backlog.take(8).map { it.wire }, parallel.map { it.wire })
        val ordinary = compare(sliding, "sliding")
        val adjacent = compare(sliding, "adjacent", probes = (2..24).map { n ->
            val i = n + 5
            val id = if (i <= 8) "slide-init-$i" else "slide-step-$i"
            Probe(n, id, "$id: metric=ok")
        })
        assertEquals(24, adjacent.size)
        assertEquals(ordinary.map { it.wire }, adjacent.map { it.wire })
        check(ordinary.all { it.input <= 272_000 })
        val sparse = compare(sliding, "sparse", keep = 8)
        val waits = sparse.indices.filter { sparse[it].choice.localResult == LocalResultKind.DEFERRED }
        check(waits.isNotEmpty() && waits.all { n -> sparse[n].choice.deferred == ResearchCode.WAIT_BATCH &&
            sparse[n].groups?.size == 1 && sparse[n + 1].removed.size >= 2 })
        check(sparse.count { it.removed.isNotEmpty() } < 19)
        check(sparse.windowed(20).all { row -> row.count { it.input <= 272_000 } >= 15 })
    }

    @Test fun authorizationAndObservations() = runTest(timeout = 4.minutes) {
        val task = stock.copy(stepAdditions = stock.stepAdditions.take(6))
        val local = simulate(task, "E/local", 0, WorkloadPolicy)
        val granted = simulate(task, "E/granted", 0, WorkloadPolicy, allowHandoff = true)
        check(local[1].choice.localResult == LocalResultKind.SELECTED)
        assertEquals(local.map { it.wire to it.choice }, granted.map { it.wire to it.choice })
        val changed = compare(task, "switch", switch = 2)
        val missing = compare(task, "missing", quote = Quote.WHOLE, missing = true)
        check(changed[1].p0 == null && changed[1].removed == local[1].removed)
        check(missing.none { it.measured } && missing[1].removed == local[1].removed)
        val ids = setOf("recent-30-a", "recent-30-b")
        val active = simulate(task, "E/active", 0, WorkloadPolicy, controls = mapOf(
            2 to Control("processed", ids.joinToString(",")), 3 to Control("activate", ids.first())), allowHandoff = true)
        check(active[1].removed.containsAll(ids))
        assertEquals(ids, active[2].restored)
        check(active[2].choice.reason == ResearchCode.ACTIVE_EVIDENCE && active.drop(3).all { it.restored.isEmpty() })
        val floor = task.copy(initialState = task.initialState.copy(policy = task.initialState.policy.copy(triggerTokens = 1000)))
        val impossible = simulate(floor, "E/floor", 0, WorkloadPolicy, missing = true)
        assertEquals(LocalResultKind.INSUFFICIENT, impossible.first().choice.localResult)
    }

    @Test fun lowPressure() = runTest(timeout = 4.minutes) {
        for (target in listOf(0, 272_000)) {
            val task = logs().let { it.copy(preferenceTokens = target,
                initialState = it.initialState.copy(policy = it.initialState.policy.copy(triggerTokens = target))) }
            suspend fun run(label: String, id: String? = "late", change: Int? = 2, missing: Boolean = false,
                hit: Int = 85, switch: Int? = null, resource: ResourcePolicy = WorkloadPolicy, work: LongLoopWorkload = task,
            ) = simulate(work, "E/$target/$label", 0, resource, changeAt = change, hitPercent = hit, missing = missing,
                switchAt = switch, controls = if (id == null) emptyMap() else mapOf(2 to Control("processed", id)))
            val behind = run("behind")
            check(behind[1].removed == setOf("late") && behind[1].extraLoss == 0)
            check(behind[1].choice.reason == ResearchCode.REDUNDANCY)
            val ahead = run("ahead", "early")
            check(ahead[1].trials.isNotEmpty() && ahead.none { it.removed.isNotEmpty() })
            val few = task.copy(stepAdditions = task.stepAdditions.take(4))
            for (hold in listOf(run("ordinary", null, work = few), run("append", change = null, work = few),
                run("zero", change = null, hit = 0, work = few), run("missing", change = null, missing = true, work = few),
                run("switch", switch = 2, work = few))) {
                check(hold.none { it.trials.isNotEmpty() || it.removed.isNotEmpty() })
            }
            val small = logs(size = 2000, length = 2).let { it.copy(preferenceTokens = target, initialState = task.initialState) }
            val marginal = run("risk", work = small)[1]
            check(marginal.before - marginal.trials.single() > 1024 && marginal.removed.isEmpty())
            val old = run("C06", resource = FrozenC06)
            assertEquals(old.first().wire, behind.first().wire)
        }
    }
}
