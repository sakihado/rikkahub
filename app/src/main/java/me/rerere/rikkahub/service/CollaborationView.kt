package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.db.entity.toolApprovalOverrides
import me.rerere.rikkahub.data.db.entity.capabilities
import kotlinx.coroutines.flow.Flow
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.LocalExecutionTarget
import me.rerere.rikkahub.data.ai.LocalResources
import me.rerere.rikkahub.data.ai.mcp.serverUrl
import me.rerere.rikkahub.data.ai.subagent.displayLabel
import me.rerere.rikkahub.data.ai.tools.WorkspaceFileWriteToolNames
import me.rerere.rikkahub.data.ai.tools.WorkspaceToolDefaultApprovals
import me.rerere.rikkahub.data.ai.tools.accessKey
import me.rerere.rikkahub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ExecutionStart
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.selectedCandidate
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.uuid.Uuid

/** Device-only controls. Neither a restored receipt nor an observer can create a grant. */
internal interface CollaborationControls {
    fun observe(id: Uuid): Flow<CollaborationSnapshot>
    suspend fun prepare(
        source: Uuid, targets: Map<String, Uuid>, objective: String, limit: Int, wakeLimit: Int = limit,
    ): CollaborationProposal
    suspend fun confirm(proposal: CollaborationProposal): Uuid
    fun end(order: InputOrigin.Assignment): List<WorkStop>
    fun revoke(source: Uuid, grantId: Uuid): List<WorkStop>
    suspend fun stopConfirmed(target: WorkStop): Boolean
}

internal data class CollaborationPeer(val id: Uuid, val node: Uuid?)

internal data class CollaborationWorkspace(val key: String, val name: String, val approvals: List<String>)

internal fun WorkspaceEntity.collaborationWorkspace(): CollaborationWorkspace {
    val overrides = toolApprovalOverrides()
    val approvals = WorkspaceToolDefaultApprovals.keys.filter {
        (it !in WorkspaceFileWriteToolNames || capabilities().fileWriteTools) && resolveWorkspaceToolApproval(it, overrides)
    }
    return CollaborationWorkspace(accessKey(), name, approvals)
}

/** The preview is rechecked on confirmation. After that, display labels never authorize
 * or invalidate work: the runtime compares the actual route, permissions and workspace. */
internal data class CollaborationEndpoint(
    val id: Uuid, val scope: String, val files: CollaborationWorkspace?,
    val model: String, val ocr: String?, val tools: Boolean, val workspaceId: Uuid?, val host: Boolean,
    val servers: String, val search: String?, val approvals: List<String>,
) {
    val workspace get() = files?.key
    fun sameDestination(other: CollaborationEndpoint) = id == other.id && scope == other.scope && workspace == other.workspace
}

internal fun Conversation.collaborationEndpoint(
    key: String, inputs: LocalResources, files: CollaborationWorkspace?,
): CollaborationEndpoint {
    // Never expose keys, headers, query parameters or paths from a custom connection.
    fun LocalExecutionTarget.destination(): String {
        val host = (setting as? ProviderSetting.ApiKey)?.baseUrl?.toHttpUrlOrNull()?.host
        return listOfNotNull(displayLabel(), host).joinToString(" · ")
    }
    val main = checkNotNull(inputs.target)
    val servers = inputs.servers.filter { it.commonOptions.enable }
    val approvals = files?.approvals.orEmpty() + servers.flatMap { server ->
        server.commonOptions.tools.filter { it.enable && it.needsApproval }.map { "${server.commonOptions.name}.${it.name}" }
    }
    return CollaborationEndpoint(id, key, files, main.destination(), inputs.ocr?.destination(),
        main.capabilities.supportsFunctions, config?.workspaceId, workspaceHostAccess,
        servers.joinToString { listOfNotNull(it.commonOptions.name, it.serverUrl.toHttpUrlOrNull()?.host).joinToString(" · ") },
        inputs.search?.displayName, approvals)
}

internal data class GrantView(
    val id: Uuid,
    val proposal: CollaborationProposal,
    val dispatched: Int,
    val woken: Int,
    val scheduling: Boolean,
    val unavailable: Set<Uuid>,
    val issues: List<String>,
)

internal enum class WorkPhase { SUBMITTING, ACCEPTED, WORKING, APPROVAL, WAITING, RETURNING, REPORTED, ENDED, VERIFY, UNCONFIRMED }

internal data class WorkView(val order: InputOrigin.Assignment, val phase: WorkPhase) {
    val canEnd get() = when (phase) {
        WorkPhase.ENDED, WorkPhase.REPORTED, WorkPhase.VERIFY -> false
        else -> true
    }
}

internal data class CollaborationSnapshot(val grant: GrantView? = null, val work: List<WorkView> = emptyList()) {
    val active get() = grant != null || work.any { it.canEnd }
}

/** Under the grant monitor. A receiver sees its own orders, never sibling targets or A's history. */
internal fun Map<Uuid, CollaborationGrant>.snapshot(id: Uuid): CollaborationSnapshot {
    val grant = get(id)?.let {
        GrantView(it.id, it.proposal, it.dispatches.size, it.wakes.size, it.scheduling,
            it.unavailable.toSet(), it.issues.values.distinct())
    }
    val work = linkedMapOf<Uuid, WorkView>()
    for (entry in values) for (visit in entry.visits.values) {
        val order = visit.order ?: continue
        if (order.sender != id && order.receiver != id) continue
        // A required background result creates a later opening of the same assignment.
        val phase = when {
            order.call in entry.ended -> if (order.call in entry.issues) WorkPhase.VERIFY else WorkPhase.ENDED
            visit.receipt == WorkPhase.UNCONFIRMED -> WorkPhase.UNCONFIRMED
            !entry.scheduling -> WorkPhase.VERIFY
            visit.reportReceived -> WorkPhase.REPORTED
            visit.finalized -> WorkPhase.RETURNING
            visit.terminal != null -> WorkPhase.WAITING
            visit.awaitingApproval -> WorkPhase.APPROVAL
            visit.workerSlot != null -> WorkPhase.WORKING
            else -> visit.receipt
        }
        work[order.call] = WorkView(order, phase)
    }
    return CollaborationSnapshot(grant, work.values.toList())
}

/** History only. A fork can display the copied text but is not either party to the receipt. */
internal data class CollaborationHistory(
    val received: List<InputOrigin.Assignment>,
    val reports: List<InputOrigin.Report>,
    val outgoing: List<DispatchSite>,
    val localInputs: Map<InputOrigin.Assignment, HistoryInput>,
) {
    val unresolved get() = outgoing.filter { site -> !site.rejected && reports.none { site.matches(it.assignment) } }

    fun query(snapshot: CollaborationSnapshot) = ReceiptQuery(
        unresolved.filterNot { site -> snapshot.work.any { site.matches(it.order) && it.phase != WorkPhase.UNCONFIRMED } },
        received.filterNot { order -> snapshot.work.any { it.order == order && (it.canEnd || it.phase == WorkPhase.REPORTED) } }.toSet(),
    )

    /** A saved receipt can resolve uncertainty, never confer control or revive scheduling. */
    fun records(snapshot: CollaborationSnapshot, receipts: List<WorkView>): List<WorkView> {
        val rows = linkedMapOf<InputOrigin.Assignment, WorkView>()
        for (work in snapshot.work) rows[work.order] = work
        for (work in receipts) {
            val live = rows[work.order]
            if (live == null || live.phase == WorkPhase.UNCONFIRMED || work.phase == WorkPhase.REPORTED) {
                rows[work.order] = work
            }
        }
        for (order in received) rows.putIfAbsent(order, WorkView(order, WorkPhase.VERIFY))
        for (report in reports) rows[report.assignment] = WorkView(report.assignment, WorkPhase.REPORTED)
        return rows.values.sortedByDescending { it.canEnd }
    }
}

internal data class ReceiptQuery(val outgoing: List<DispatchSite>, val incoming: Set<InputOrigin.Assignment>) {
    fun resolve(orders: List<InputOrigin.Assignment>, reports: List<InputOrigin.Report>): List<WorkView> =
        outgoing.mapNotNull { site -> orders.singleOrNull(site::matches)?.let { WorkView(it, WorkPhase.VERIFY) } } +
            incoming.map { order ->
                val delivered = reports.any { it.assignment == order }
                WorkView(order, if (delivered) WorkPhase.REPORTED else WorkPhase.VERIFY)
            }
}

internal data class DispatchSite(
    val sender: Uuid, val reply: Uuid, val execution: Uuid, val branch: String,
    val call: Uuid, val scope: String, val rejected: Boolean,
) {
    fun matches(order: InputOrigin.Assignment) = order.sender == sender && order.reply == reply &&
        order.execution == execution && order.branch == branch && order.call == call && order.grantId.toString() == scope
}

internal fun Conversation.collaborationHistory(): CollaborationHistory {
    val received = mutableListOf<InputOrigin.Assignment>()
    val reports = mutableListOf<InputOrigin.Report>()
    val outgoing = mutableListOf<DispatchSite>()
    val inputs = mutableMapOf<InputOrigin.Assignment, HistoryInput>()
    for (node in messageNodes) {
        val candidate = node.selectedCandidate ?: continue
        val input = candidate.originals.singleOrNull() as? HistoryInput
        if (input != null) when (val origin = input.receiptIn(id)) {
            is InputOrigin.Assignment -> {
                received.add(origin)
                inputs[origin] = input
            }
            is InputOrigin.Report -> {
                reports.add(origin)
                inputs[origin.assignment] = input
            }
            else -> Unit
        }
        for ((call, item) in candidate.calls) {
            if (item.declaration.name != ASSIGN_SESSION) continue
            val scope = item.declaration.executionScope ?: continue
            val execution = item.dispatch?.executionId ?: continue
            val run = candidate.originals.firstOrNull { it is ExecutionStart && it.id == execution } as? ExecutionStart ?: continue
            if (run.conversationId != id || run.diagnostic) continue
            val rejected = item.result?.let { it.outcome != LocalResult.Outcome.SUCCESS } == true
            outgoing.add(DispatchSite(id, candidate.id, execution, run.branchKey, call, scope, rejected))
        }
    }
    return CollaborationHistory(received, reports, outgoing, inputs)
}
