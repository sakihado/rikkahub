package me.rerere.rikkahub.service

import me.rerere.ai.ui.AssistantStopReason
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.ReportSource
import kotlin.uuid.Uuid

/** All mutable fields are owned by SessionCollaboration's single, process-local monitor.
 * Keep identities across session eviction, not Job, Conversation or transcript snapshots. */
internal class CollaborationGrant(val proposal: CollaborationProposal) {
    val id = Uuid.random()
    // Losing A's receipt blocks future scheduling, not a B opening already accepted in SQL.
    var scheduling = true
    val dispatches = mutableSetOf<Uuid>()
    val wakes = mutableSetOf<Uuid>()
    val ended = mutableSetOf<Uuid>()
    val unavailable = mutableSetOf<Uuid>()
    val visits = mutableMapOf<Pair<Uuid, Uuid>, CollaborationVisit>()
    val pending = linkedMapOf<Uuid, CollaborationWake>()
    val issues = mutableMapOf<Uuid, String>()

    fun visit(endpoint: CollaborationEndpoint, opening: Uuid, order: InputOrigin.Assignment? = null): CollaborationVisit =
        visits.getOrPut(endpoint.id to opening) { CollaborationVisit(this, endpoint, opening, order) }

    /** Only one assignment can be in progress at a receiver. Follow its newest opening,
     * including a pending background continuation, not an earlier progress response. */
    fun occupied(receiver: Uuid): Boolean {
        val latest = visits.values.lastOrNull { it.order?.receiver == receiver } ?: return false
        return latest.order?.call !in ended && !latest.finalized
    }

    fun end(call: Uuid) {
        ended.add(call)
        pending.values.removeAll { it.visit.order?.call == call }
    }
}

/** A worker stays a worker across approvals and associated background results. A report is
 * a *new* director opening, authorized only by this in-memory entry, never by its USER role. */
internal class CollaborationVisit(
    val grant: CollaborationGrant,
    val endpoint: CollaborationEndpoint,
    val opening: Uuid,
    val order: InputOrigin.Assignment?,
) {
    val tasks = mutableMapOf<String, ShellDependency>()
    var missing: String? = null
    var terminal: ReportSource? = null
    private var handedOff = false
    val finalized get() = handedOff && tasks.values.none { it.scheduled }

    fun next(): CollaborationWake? {
        val result = terminal ?: return null
        if (handedOff) return null
        if (order == null) {
            val ready = tasks.values.filter { !it.scheduled && !it.consumed && !it.lost && it.notice != null }
            if (ready.isEmpty() || result.reason != AssistantStopReason.COMPLETED) return null
            return CollaborationWake(this, result, ready)
        }
        if (result.reason == AssistantStopReason.COMPLETED) {
            val required = tasks.values.filter { it.version != null && !it.consumed }
            val lost = required.firstOrNull { it.lost }
            if (lost != null) missing = "${lost.task} (${lost.version})"
            if (missing == null && required.isNotEmpty()) {
                if (!required.all { it.notice != null }) return null
                handedOff = true
                return CollaborationWake(this, result, required)
            }
        }
        handedOff = true
        return CollaborationWake(this, result, emptyList())
    }
}

/** Empty tasks: a terminal report to the director. Otherwise a runtime event to its own
 * producer. Neither kind is ever in the user queue or available to takeNotices(). */
internal class CollaborationWake(
    val visit: CollaborationVisit,
    val result: ReportSource,
    val tasks: List<ShellDependency>,
) {
    val id = Uuid.random()
    val destination = if (tasks.isEmpty()) visit.grant.proposal.source else visit.endpoint
    val order = visit.order
    val report = tasks.isEmpty()
    init { tasks.forEach { it.scheduled = true } }

    fun notice() = HistoryInput(InputOrigin.Runtime, tasks.map { it.inputPart() }, id)
}
