package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import me.rerere.rikkahub.data.model.AcpConfig
import me.rerere.rikkahub.data.model.Conversation

/** Selection is not a model or a new type of conversation. Reset is still remote, never
 * implicit permission to replay the input locally. */
enum class TurnDriver { CLIENT, NATIVE }
fun Conversation.driver() = if (config?.acp == null) TurnDriver.CLIENT else TurnDriver.NATIVE

fun AcpConfig.readyForTurn() = !needsReset && backendId == AcpConfig.LOCAL

enum class Opening { INBOX, REPORT, ASSIGNMENT, REGENERATE, BREAKPOINT, MAINTENANCE, APPROVAL, REVIEW }

class Admission(
    private val exists: Boolean, private val awaiting: Boolean, private val submitting: Boolean,
    private val paused: Boolean, private val queued: Boolean, private val reserved: Boolean,
) {
    val drain get() = !awaiting && !submitting
    val exclusive get() = drain && !queued && !reserved
    val direct get() = exists && exclusive && !paused
    fun permits(source: Opening) = when (source) {
        Opening.INBOX -> drain && !paused
        Opening.REPORT, Opening.ASSIGNMENT -> direct
        Opening.REGENERATE, Opening.BREAKPOINT, Opening.MAINTENANCE -> !submitting
        Opening.APPROVAL, Opening.REVIEW -> true // These enqueue a decision, not a second execution.
    }
}

/** Caller and completion use the same monitor as branch edits, inbox dequeue and stop.
 * The waiter must not replace a dispatch identity during a suspended terminal write. */
class MainSlot(
    private val lock: Any,
    private val admission: () -> Admission,
    private val changed: (Opening?) -> Unit,
    private val released: (Throwable?) -> Unit,
) {
    @Volatile var owner: Job? = null
        private set
    private val active = linkedSetOf<Job>()
    private class Decision(val source: Opening, val grant: CompletableDeferred<Unit>)
    private val waiting = linkedMapOf<Job, Decision>()
    val idle get() = synchronized(lock) { active.isEmpty() && admission().exclusive }
    val drain get() = synchronized(lock) { owner == null && admission().drain }

    fun start(source: Opening, claim: () -> Job?): Job? = synchronized(lock) {
        require(source != Opening.APPROVAL && source != Opening.REVIEW)
        if (owner != null || active.isNotEmpty() || !admission().permits(source)) return null
        val job = claim() ?: return null
        install(job, source)
        track(job)
        job.start()
        job
    }

    fun decision(source: Opening, launch: (suspend () -> Unit) -> Job, run: suspend () -> Unit) = synchronized(lock) {
        require(source == Opening.APPROVAL || source == Opening.REVIEW)
        val grant = CompletableDeferred<Unit>()
        val job = launch { grant.await(); run() }
        if (owner == null) {
            install(job, source)
            track(job)
            grant.complete(Unit)
            job.start()
        } else {
            // Keep the whole host job lazy until handover, including foreground protection.
            // The gate also protects against a join starting a lazy job early.
            waiting[job] = Decision(source, grant)
            track(job)
        }
        job
    }

    private fun install(job: Job?, source: Opening?) {
        owner = job
        changed(source)
    }

    private fun track(job: Job) {
        active.add(job)
        job.invokeOnCompletion { cause ->
            synchronized(lock) {
                active.remove(job)
                waiting.remove(job)
                if (owner !== job) return@synchronized
                val next = waiting.keys.firstOrNull { !it.isCancelled && !it.isCompleted }
                if (next == null) {
                    install(null, null)
                    released(cause)
                } else {
                    val decision = waiting.remove(next)!!
                    install(next, decision.source)
                    decision.grant.complete(Unit)
                    next.start()
                }
            }
        }
    }

    fun cancel(): List<Job> = synchronized(lock) {
        active.toList().also { jobs -> jobs.asReversed().forEach { it.cancel() } }
    }

    /** Invalidate first, so a late completion cannot advance a discarded session. */
    fun invalidate() = synchronized(lock) { install(null, null); cancel() }

    // Explicit owner replacement for lifecycle and replacement-race probes. Not an admission path.
    fun replace(job: Job?, cancelPrevious: Boolean, source: Opening) = synchronized(lock) {
        val previous = owner
        install(job, job?.let { source })
        if (cancelPrevious) previous?.cancel()
        if (job != null) {
            track(job)
            job.start()
        }
    }
}
