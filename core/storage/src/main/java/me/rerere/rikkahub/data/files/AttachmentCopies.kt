package me.rerere.rikkahub.data.files

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A backup or fork must keep its source files from snapshot through the last copy. Only
 * physical reclamation competes with copies, never a SQL checkpoint or an ordinary file write.
 * A busy deletion stays in the existing pending-cleanup journal for a later sweep. */
class AttachmentCopies {
    private val gate = Mutex()

    // Hint only. Deletion must still acquire the gate after the reference checks.
    internal val busy get() = gate.isLocked

    suspend fun <T> copying(copy: suspend () -> T): T = gate.withLock { copy() }

    suspend fun reclaim(delete: suspend () -> Boolean): Boolean {
        if (!gate.tryLock()) return false
        return try { delete() } finally { gate.unlock() }
    }
}
