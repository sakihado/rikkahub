package me.rerere.rikkahub.data.ai.subagent

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.ai.core.TokenUsage
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeMark
import kotlin.uuid.Uuid

internal enum class RunPhase { PREPARING, MODEL, TOOLS, STOPPING, RETURNED, INTERRUPTED }
internal enum class ActivityKind { MODEL_STARTED, MODEL_RETURNED, TOOL_STARTED, TOOL_RETURNED }

/** Tool index is local to the child reply, never a parent part or a provider-supplied id. */
internal data class ActivityEntry(
    val kind: ActivityKind,
    val step: Int,
    val elapsedMs: Long,
    val toolIndex: Int? = null,
    val toolName: String? = null,
)

/** Process-local telemetry only. RETURNED is not proof that a parent checkpoint succeeded. */
internal data class RunActivity(
    val parentId: Uuid,
    val runId: Uuid,
    val model: String,
    val started: TimeMark,
    val phase: RunPhase = RunPhase.PREPARING,
    val steps: Int = 0,
    val toolCalls: Int = 0,
    val usage: TokenUsage? = null,
    val runningTools: Map<Int, String> = emptyMap(),
    val trace: List<ActivityEntry> = emptyList(),
    val durationMs: Long? = null,
) {
    val elapsedMs get() = durationMs ?: started.elapsedNow().inWholeMilliseconds
    val canStop get() = phase == RunPhase.PREPARING || phase == RunPhase.MODEL || phase == RunPhase.TOOLS
}

/** One registry per conversation session. The local backend passes it down as coroutine context;
 * collecting the read-only snapshots never acquires a session, starts a job or owns a model request. */
internal class SubagentActivities : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SubagentActivities> {
        private const val MAX_RECENT = 8
        private const val MAX_TRACE = 32
    }

    private val jobs = mutableMapOf<Uuid, Job>()
    private val snapshots = MutableStateFlow<Map<Uuid, RunActivity>>(emptyMap())
    val state = snapshots.asStateFlow()

    @Synchronized
    fun start(activity: RunActivity, child: Job) {
        check(activity.runId !in jobs && jobs.size < 2) { "Unexpected child concurrency" }
        jobs[activity.runId] = child
        publish(activity)
    }

    @Synchronized
    fun progress(runId: Uuid, event: ActivityEntry, usage: TokenUsage?) {
        val current = snapshots.value[runId]?.takeIf { it.canStop } ?: return
        val running = when (event.kind) {
            ActivityKind.TOOL_STARTED -> current.runningTools + (checkNotNull(event.toolIndex) to checkNotNull(event.toolName))
            ActivityKind.TOOL_RETURNED -> current.runningTools - checkNotNull(event.toolIndex)
            else -> current.runningTools
        }
        val phase = when (event.kind) {
            ActivityKind.MODEL_STARTED -> RunPhase.MODEL
            else -> if (running.isNotEmpty()) RunPhase.TOOLS else RunPhase.PREPARING
        }
        publish(current.copy(
            phase = phase, steps = event.step, usage = usage, runningTools = running,
            toolCalls = current.toolCalls + if (event.kind == ActivityKind.TOOL_STARTED) 1 else 0,
            trace = current.trace.takeLast(MAX_TRACE - 1) + event,
        ))
    }

    fun stop(parentId: Uuid, runId: Uuid): Boolean {
        val child = synchronized(this) {
            val current = snapshots.value[runId] ?: return false
            if (current.parentId != parentId || !current.canStop) return false
            val job = jobs[runId]?.takeIf { it.isActive } ?: return false
            publish(current.copy(phase = RunPhase.STOPPING))
            job
        }
        // Never cancel the scheduler's async worker: that would also abort its siblings and parent.
        child.cancel()
        return true
    }

    @Synchronized
    fun finish(runId: Uuid, returned: Boolean, usage: TokenUsage?) {
        if (jobs.remove(runId) == null) return
        val current = snapshots.value.getValue(runId)
        publish(current.copy(
            phase = if (returned) RunPhase.RETURNED else RunPhase.INTERRUPTED,
            usage = usage, durationMs = current.elapsedMs, runningTools = emptyMap(),
        ))
    }

    // Caller owns the session's generation jobs and cancels them on replacement or eviction.
    @Synchronized
    fun clear() {
        jobs.clear()
        snapshots.value = emptyMap()
    }

    private fun publish(activity: RunActivity) {
        val next = snapshots.value + (activity.runId to activity)
        val oldest = if (next.size > MAX_RECENT) next.keys.firstOrNull { it !in jobs } else null
        snapshots.value = if (oldest == null) next else next - oldest
    }
}
