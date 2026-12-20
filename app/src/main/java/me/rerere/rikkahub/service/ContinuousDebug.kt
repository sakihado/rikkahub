package me.rerere.rikkahub.service

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.uuid.Uuid

const val DEBUG_MAX_SENDS = 30
const val DEBUG_PER_MINUTE = 6

/** Only a local confirmation can supply these options; never parse them from tool arguments. */
data class DebugGrantOptions(val minutes: Int, val allowReplies: Boolean) {
    init { require(minutes == 15 || minutes == 30 || minutes == 60) }
}

data class DebugCardDecision(
    val toolCallId: String,
    val requestId: String?,
    val approved: Boolean,
    val grant: DebugGrantOptions? = null,
)

internal data class DebugGrantTarget(val snapshot: DebugTargetSnapshot, val scopeKey: String)

internal data class DebugLease(
    val scopeKey: String,
    val allowReplies: Boolean,
    val deadline: Long,
    val id: Uuid = Uuid.random(),
    val sends: List<Long> = emptyList(),
) {
    fun permits(share: Boolean, now: Long) = now < deadline && (!share || allowReplies) &&
        sends.size < DEBUG_MAX_SENDS && sends.count { now - it < 60_000L } < DEBUG_PER_MINUTE
}

/** Access under ChatDiagnostics' lock. A lease survives conversation eviction, never process death. */
internal class ContinuousDebug(private val clock: () -> Long = { SystemClock.elapsedRealtime() }) {
    private val leases = MutableStateFlow<Map<Pair<Uuid, Uuid>, DebugLease>>(emptyMap())
    val state = leases.asStateFlow()

    fun start(observer: Uuid, target: Uuid, scopeKey: String, options: DebugGrantOptions): DebugLease {
        val lease = DebugLease(scopeKey, options.allowReplies, clock() + options.minutes * 60_000L)
        leases.value = leases.value + ((observer to target) to lease)
        return lease
    }

    fun stop(observer: Uuid, target: Uuid) {
        leases.value = leases.value - (observer to target)
    }

    fun removeConversation(id: Uuid) {
        leases.value = leases.value.filterKeys { (observer, target) -> observer != id && target != id }
    }

    fun valid(observer: Uuid, target: Uuid, scopeKey: String? = null): DebugLease? {
        val lease = leases.value[observer to target] ?: return null
        if (clock() >= lease.deadline || (scopeKey != null && scopeKey != lease.scopeKey)) {
            stop(observer, target)
            return null
        }
        return lease
    }

    fun candidate(observer: Uuid, target: Uuid, scopeKey: String, share: Boolean): Uuid? =
        valid(observer, target, scopeKey)?.takeIf { it.permits(share, clock()) }?.id

    /** Recheck the original lease identity and quota at the actual handoff, not just at card creation. */
    fun charge(observer: Uuid, target: Uuid, id: Uuid, scopeKey: String, share: Boolean): Boolean {
        val lease = valid(observer, target) ?: return false
        if (lease.id != id) return false
        if (scopeKey != lease.scopeKey) {
            stop(observer, target)
            return false
        }
        val now = clock()
        if (!lease.permits(share, now)) return false
        if (lease.sends.size + 1 >= DEBUG_MAX_SENDS) stop(observer, target)
        else leases.value = leases.value + ((observer to target) to lease.copy(sends = lease.sends + now))
        return true
    }
}
