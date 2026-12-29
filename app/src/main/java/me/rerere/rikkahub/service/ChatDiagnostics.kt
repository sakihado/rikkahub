package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.rikkahub.data.ai.context.ContextArgumentException
import me.rerere.rikkahub.data.ai.context.ContextStateException
import me.rerere.rikkahub.data.ai.context.DiagnosticErrorCode
import java.io.File
import java.util.ArrayDeque
import kotlin.uuid.Uuid

private fun Throwable?.diagnosticErrorClass(): String? = when (val active = this?.takeUnless { it is CancellationException }) {
    null -> null
    is ContextStateException -> "IllegalStateException"
    is ContextArgumentException -> "IllegalArgumentException"
    else -> active.javaClass.simpleName
}

private fun Throwable?.diagnosticErrorCode(explicit: String? = null): String? =
    explicit ?: (this?.takeUnless { it is CancellationException } as? DiagnosticErrorCode)?.errorCode

private const val MAX_TRACE_EVENTS = 256
private const val MAX_TARGETS = 32
private const val MAX_REQUESTS = 128
private const val MAX_CAPTURED_REQUESTS = 4
private const val MAX_APPROVED_DUMPS = 8
private const val MAX_ACTION_LENGTH = 32 * 1024
private const val MAX_SHARED_REPLY_LENGTH = 8 * 1024
private const val DEBUG_PROPOSAL_TTL_MS = 10 * 60 * 1000L

const val DEBUG_SESSIONS_TOOL_NAME = "debug_sessions"
const val DEBUG_CONVERSATION_TOOL_NAME = "debug_conversation"
const val DEBUG_TRACE_TOOL_NAME = "debug_trace"
const val DEBUG_RENDER_TOOL_NAME = "debug_render"
const val DEBUG_READ_TOOL_NAME = "debug_read"
const val DEBUG_ACTION_TOOL_NAME = "debug_action"
// Never allow a persisted legacy card to fall through to generic tool approval.
internal val debugExecutionTools = setOf(DEBUG_ACTION_TOOL_NAME, "debug_send_request")
internal val allDebugTools = debugExecutionTools + setOf(
    DEBUG_READ_TOOL_NAME, DEBUG_SESSIONS_TOOL_NAME, DEBUG_CONVERSATION_TOOL_NAME, DEBUG_TRACE_TOOL_NAME,
    DEBUG_RENDER_TOOL_NAME,
)

/** A safe, non-content snapshot exposed to the local diagnostics tools. */
data class DebugTargetSnapshot(
    val conversationId: Uuid,
    val shortId: String,
    val title: String = "",
    val engine: String = "standard",
    val runtimeVersion: String = "unknown",
    val model: String = "unknown",
    val workspace: String? = null,
    val phase: String = "idle",
    val task: String? = null,
    val queueSize: Int = 0,
    val awaitingApproval: Boolean = false,
    val connection: String = "unknown",
    val lastPersistedAt: Long? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Serializable
data class DebugTraceEvent(
    val seq: Long,
    val at: Long,
    val phase: String,
    val kind: String,
    val turn: String? = null,
    val requestId: String? = null,
    val count: Int? = null,
    val bytes: Long? = null,
    val errorClass: String? = null,
    val errorCode: String? = null,
)

enum class DebugRequestStatus {
    PROPOSED,
    CONSUMED,
    ACCEPTED,
    BUSY,
    STALE,
    DENIED,
    UNKNOWN,
    FAILED,
}

internal sealed interface DebugDispatchResult {
    data object Accepted : DebugDispatchResult
    data class Rejected(val status: DebugRequestStatus, val message: String) : DebugDispatchResult
}

/** Revalidate the approved snapshot immediately before invoking the real target scheduler. */
internal fun dispatchApprovedDebugRequest(
    proposal: DebugActionProposal,
    actualTargetId: Uuid?,
    authorized: Boolean,
    persisted: Boolean,
    modelAvailable: Boolean,
    busy: Boolean,
    currentVersion: String?,
    dispatch: () -> Unit,
): DebugDispatchResult {
    val targetId = actualTargetId
        ?: return DebugDispatchResult.Rejected(DebugRequestStatus.UNKNOWN, "Target no longer exists")
    if (proposal.targetId != targetId || proposal.observerId == targetId || !authorized) {
        return DebugDispatchResult.Rejected(DebugRequestStatus.DENIED, "Diagnostic authorization is no longer valid")
    }
    if (!persisted || !modelAvailable) {
        return DebugDispatchResult.Rejected(DebugRequestStatus.UNKNOWN, "Target conversation or model is unavailable")
    }
    if (busy) {
        return DebugDispatchResult.Rejected(DebugRequestStatus.BUSY, "Action unavailable in current target state")
    }
    if (proposal.targetVersion == null || currentVersion != proposal.targetVersion) {
        return DebugDispatchResult.Rejected(DebugRequestStatus.STALE, "Target state changed after approval")
    }
    return try {
        dispatch()
        DebugDispatchResult.Accepted
    } catch (e: Exception) {
        DebugDispatchResult.Rejected(DebugRequestStatus.FAILED, "Target rejected the approved action")
    }
}

internal data class DebugActionProposal(
    val requestId: String,
    val observerId: Uuid,
    val toolCallId: String,
    val targetId: Uuid?,
    val target: String,
    val preview: String,
    val reason: String,
    val targetSnapshot: DebugTargetSnapshot?,
    val createdAt: Long,
    val expiresAt: Long,
    val targetVersion: String?,
    val action: ConversationAction,
    val scopeKey: String? = null,
    val leaseId: Uuid? = null,
)

enum class DebugExecution { NOT_STARTED, RUNNING, WAITING_APPROVAL, COMPLETED, FAILED, CANCELLED, TRUNCATED, STEP_LIMIT }

internal fun AgentFinishReason.debugExecution(): DebugExecution = when (this) {
    AgentFinishReason.Completed -> DebugExecution.COMPLETED
    is AgentFinishReason.AwaitingApproval -> DebugExecution.WAITING_APPROVAL
    AgentFinishReason.Truncated -> DebugExecution.TRUNCATED
    AgentFinishReason.StepLimitReached -> DebugExecution.STEP_LIMIT
    AgentFinishReason.Paused -> DebugExecution.RUNNING
}

internal fun AgentFinishReason.debugStage(): String = if (this == AgentFinishReason.Paused) "paused" else debugExecution().name.lowercase()

data class DebugRequestRecord(
    val requestId: String,
    val observerId: Uuid,
    val targetId: Uuid?,
    val target: String,
    val status: DebugRequestStatus,
    val reason: String,
    val createdAt: Long,
    val updatedAt: Long,
    val targetRequestId: String? = null,
    internal val scopeKey: String? = null,
    val errorClass: String? = null,
    val errorCode: String? = null,
    val result: JsonObject? = null,
    val replyPreview: String? = null,
    val replyTruncated: Boolean = false,
    val execution: DebugExecution = DebugExecution.NOT_STARTED,
    val stage: String? = null,
    val startedAt: Long? = null,
    val firstOutputAt: Long? = null,
    val replyId: Uuid? = null,
    val toolCalls: Int = 0,
    val persisted: Boolean = false,
    val shown: Boolean = false,
    val continuous: Boolean = false,
)

/**
 * In-process diagnostics registry.
 *
 * It deliberately knows nothing about ChatService or model providers. ChatService publishes safe
 * snapshots/events; local tools only read this registry. Grants are process-scoped by design.
 */
class ChatDiagnostics internal constructor(
    scope: CoroutineScope,
    diagnosticsDir: () -> File,
    private val continuous: ContinuousDebug,
) {
    constructor(scope: CoroutineScope, diagnosticsDir: () -> File) : this(scope, diagnosticsDir, ContinuousDebug())

    private val journal = DiagnosticJournal(scope, diagnosticsDir)
    private val revisions = MutableStateFlow(0L)
    private val pendingCards = MutableStateFlow<Map<String, Long>>(emptyMap())
    internal val cardDeadlines = pendingCards.asStateFlow()

    private fun publishCardsLocked() {
        pendingCards.value = proposals.values.associate { it.requestId to it.expiresAt }
    }

    private val processTag = Uuid.random().toString().take(8)
    private val lock = Any()
    internal val leases = continuous.state
    private val grants = mutableMapOf<Uuid, MutableSet<Uuid>>()
    private val shortIds = mutableMapOf<Uuid, String>()
    private val reverseShortIds = mutableMapOf<String, Uuid>()
    private val requestShapes = mutableMapOf<Uuid, JsonObject>()
    private val requestCaptures = mutableMapOf<Uuid, ArrayDeque<CapturedDebugRequest>>()
    private val approvedDumps = LinkedHashMap<String, ApprovedDebugDump>()
    private val snapshots = mutableMapOf<Uuid, DebugTargetSnapshot>()
    private val traces = mutableMapOf<Uuid, ArrayDeque<DebugTraceEvent>>()
    private val traceStarts = mutableMapOf<Uuid, Long>()
    private val proposals = mutableMapOf<Pair<Uuid, String>, DebugActionProposal>()
    private val requests = LinkedHashMap<String, DebugRequestRecord>()
    private var shortIdCounter = 0
    private var requestCounter = 0
    private var turnCounter = 0L
    private var captureCounter = 0L

    private data class ApprovedDebugDump(
        val requestId: String,
        val observerId: Uuid,
        val targetId: Uuid,
        val json: String,
    )

    suspend fun authorizeWithHistory(observerId: Uuid, targetId: Uuid, snapshot: DebugTargetSnapshot): String? {
        val history = journal.load(targetId)
        return synchronized(lock) {
            val id = authorize(observerId, targetId, snapshot) ?: return@synchronized null
            if (history.isNotEmpty() && targetId !in traces) {
                traces[targetId] = ArrayDeque(history)
                traceStarts[targetId] = history.first().at
            }
            id
        }
    }

    fun authorize(observerId: Uuid, targetId: Uuid, snapshot: DebugTargetSnapshot? = null): String? = synchronized(lock) {
        if (observerId == targetId) return@synchronized null
        val targetShortId = shortIds[targetId] ?: run {
            if (shortIds.size >= MAX_TARGETS) return@synchronized null
            nextShortId().also { shortId ->
                shortIds[targetId] = shortId
                reverseShortIds[shortId] = targetId
            }
        }
        grants.getOrPut(observerId) { mutableSetOf() }.add(targetId)
        snapshot?.let { snapshots[targetId] = it.copy(shortId = targetShortId) }
        targetShortId
    }

    fun revoke(observerId: Uuid, targetId: Uuid) {
        synchronized(lock) {
            continuous.stop(observerId, targetId)
            grants[observerId]?.let { targets ->
                targets.remove(targetId)
                if (targets.isEmpty()) grants.remove(observerId)
            }
            proposals.entries.removeIf { it.value.observerId == observerId && it.value.targetId == targetId }
            requests.entries.removeIf { (reqId, req) ->
                val drop = req.observerId == observerId && req.targetId == targetId
                if (drop) dispatchedEditReceipts.remove(reqId)
                drop
            }
            approvedDumps.entries.removeIf { it.value.observerId == observerId && it.value.targetId == targetId }
            removeUntrackedTargetLocked(targetId)
            publishCardsLocked()
            revisions.value++
        }
    }

    internal fun revokeObserver(observer: Uuid) = synchronized(lock) {
        grants[observer]?.toList()?.forEach { target -> revoke(observer, target) }
    }

    fun revokeConversation(conversationId: Uuid) {
        synchronized(lock) {
            continuous.removeConversation(conversationId)
            val observed = grants.remove(conversationId).orEmpty()
            grants.entries.removeIf { (_, targets) ->
                targets.remove(conversationId)
                targets.isEmpty()
            }
            proposals.entries.removeIf { (_, proposal) ->
                proposal.observerId == conversationId || proposal.targetId == conversationId
            }
            requests.entries.removeIf { (_, request) ->
                request.observerId == conversationId || request.targetId == conversationId
            }
            approvedDumps.entries.removeIf { (_, dump) ->
                dump.observerId == conversationId || dump.targetId == conversationId
            }
            observed.forEach(::removeUntrackedTargetLocked)
            removeUntrackedTargetLocked(conversationId)
            journal.delete(conversationId)
            publishCardsLocked()
            revisions.value++
        }
    }

    internal fun startContinuous(observer: Uuid, target: DebugGrantTarget, options: DebugGrantOptions): Boolean = synchronized(lock) {
        val id = target.snapshot.conversationId
        if (authorizedTargetIdLocked(observer, target.snapshot.shortId) != id) return@synchronized false
        continuous.start(observer, id, target.scopeKey, options)
        true
    }

    internal fun stopContinuous(observer: Uuid, target: Uuid) = synchronized(lock) {
        continuous.stop(observer, target)
    }

    internal fun expireLeases() = synchronized(lock) {
        leases.value.keys.forEach { (observer, target) -> continuous.valid(observer, target) }
    }

    internal fun validateScope(target: Uuid, scopeKey: String) = synchronized(lock) {
        leases.value.keys.filter { it.second == target }.forEach { (observer, _) ->
            continuous.valid(observer, target, scopeKey)
        }
    }

    /** Keep revocation, the final quota check and the synchronous handoff in one critical section. */
    internal fun schedule(
        proposal: DebugActionProposal,
        scopeKey: String,
        options: DebugGrantOptions?,
        handoff: () -> Unit,
    ): Boolean = synchronized(lock) {
        val id = proposal.targetId ?: return@synchronized false
        val observer = proposal.observerId
        val request = requests[proposal.requestId] ?: return@synchronized false
        if (request.status != DebugRequestStatus.CONSUMED || request.targetId != id || request.observerId != observer ||
            request.execution != DebugExecution.NOT_STARTED || id !in grants[observer].orEmpty() ||
            proposal.scopeKey != scopeKey || proposal.expiresAt <= System.currentTimeMillis()
        ) return@synchronized false
        if (proposal.action.requiresManualSingleApproval && (proposal.leaseId != null || options != null)) {
            return@synchronized false
        }
        val lease = proposal.leaseId
        if (lease != null && !continuous.charge(observer, id, lease, scopeKey)) return@synchronized false
        progress(proposal.requestId, "submitting")
        handoff()
        if (lease == null && options != null && !proposal.action.requiresManualSingleApproval) {
            continuous.start(observer, id, scopeKey, options)
        }
        true
    }

    fun isAuthorized(observerId: Uuid, targetId: Uuid): Boolean = synchronized(lock) {
        targetId in grants[observerId].orEmpty()
    }

    fun isAuthorized(observerId: Uuid, targetShortId: String): Boolean = synchronized(lock) {
        reverseShortIds[targetShortId]?.let { it in grants[observerId].orEmpty() } == true
    }

    fun snapshotFor(observerId: Uuid, targetShortId: String): DebugTargetSnapshot? = synchronized(lock) {
        val targetId = reverseShortIds[targetShortId] ?: return@synchronized null
        if (targetId !in grants[observerId].orEmpty()) return@synchronized null
        snapshots[targetId]
    }

    fun snapshotsFor(observerId: Uuid): List<DebugTargetSnapshot> = synchronized(lock) {
        grants[observerId].orEmpty().mapNotNull { snapshots[it] }.sortedBy { it.shortId }
    }

    fun updateSnapshot(snapshot: DebugTargetSnapshot) {
        synchronized(lock) {
            if (!isTrackedLocked(snapshot.conversationId)) return
            val shortId = shortIds[snapshot.conversationId] ?: return
            snapshots[snapshot.conversationId] = snapshot.copy(
                shortId = shortId,
                lastPersistedAt = snapshot.lastPersistedAt ?: snapshots[snapshot.conversationId]?.lastPersistedAt,
            )
        }
    }

    internal fun publishShape(id: Uuid, shape: JsonObject) = synchronized(lock) {
        if (isTrackedLocked(id)) requestShapes[id] = shape
    }

    internal fun shapeFor(observer: Uuid, shortId: String): JsonObject? = synchronized(lock) {
        authorizedTargetIdLocked(observer, shortId)?.let(requestShapes::get)
    }

    internal fun recordProjectedStep(targetId: Uuid, turn: String, step: JsonObject) = synchronized(lock) {
        if (!isTrackedLocked(targetId)) return@synchronized
        val queue = requestCaptures.getOrPut(targetId) { ArrayDeque() }
        captureCounter += 1
        queue.addLast(
            CapturedDebugRequest(
                seq = captureCounter,
                turn = turn,
                capturedAt = System.currentTimeMillis(),
                projectedStep = step,
                outboundHttp = null,
            )
        )
        while (queue.size > MAX_CAPTURED_REQUESTS) queue.removeFirst()
    }

    internal fun recordOutboundHttp(targetId: Uuid, http: JsonObject) = synchronized(lock) {
        if (!isTrackedLocked(targetId)) return@synchronized
        val queue = requestCaptures.getOrPut(targetId) { ArrayDeque() }
        val last = queue.peekLast()
        if (last != null && last.outboundHttp == null) {
            queue.removeLast()
            queue.addLast(last.copy(outboundHttp = http))
        } else {
            captureCounter += 1
            queue.addLast(
                CapturedDebugRequest(
                    seq = captureCounter,
                    turn = last?.turn,
                    capturedAt = System.currentTimeMillis(),
                    projectedStep = last?.projectedStep,
                    outboundHttp = http,
                )
            )
            while (queue.size > MAX_CAPTURED_REQUESTS) queue.removeFirst()
        }
    }

    internal fun latestCapture(observer: Uuid, shortId: String): CapturedDebugRequest? = synchronized(lock) {
        val targetId = authorizedTargetIdLocked(observer, shortId) ?: return@synchronized null
        requestCaptures[targetId]?.peekLast()
    }

    internal fun recordApprovedDump(observer: Uuid, targetId: Uuid, requestId: String, json: String) = synchronized(lock) {
        if (targetId !in grants[observer].orEmpty()) return@synchronized
        approvedDumps[requestId] = ApprovedDebugDump(requestId, observer, targetId, json)
        while (approvedDumps.size > MAX_APPROVED_DUMPS) {
            val oldest = approvedDumps.keys.firstOrNull() ?: break
            approvedDumps.remove(oldest)
        }
    }

    internal fun approvedDumpFor(observer: Uuid, shortId: String, requestId: String? = null): String? = synchronized(lock) {
        val targetId = authorizedTargetIdLocked(observer, shortId) ?: return@synchronized null
        if (requestId != null) {
            approvedDumps[requestId]?.takeIf { it.observerId == observer && it.targetId == targetId }?.json
        } else {
            approvedDumps.values.lastOrNull { it.observerId == observer && it.targetId == targetId }?.json
        }
    }

    fun isTracked(id: Uuid): Boolean = synchronized(lock) { id in shortIds }

    fun nextTurnToken(): String = synchronized(lock) {
        turnCounter += 1
        "t$processTag-$turnCounter"
    }

    fun record(
        targetId: Uuid,
        phase: String,
        kind: String,
        turn: String? = null,
        requestId: String? = null,
        count: Int? = null,
        bytes: Long? = null,
        error: Throwable? = null,
        errorCode: String? = null,
    ) {
        synchronized(lock) {
            if (!isTrackedLocked(targetId)) return
            val now = System.currentTimeMillis()
            val start = traceStarts.getOrPut(targetId) { now }
            val targetTrace = traces.getOrPut(targetId) { ArrayDeque() }
            val next = DebugTraceEvent(
                seq = (targetTrace.peekLast()?.seq ?: 0L) + 1,
                at = now,
                phase = phase,
                kind = kind,
                turn = turn,
                requestId = requestId,
                count = count,
                bytes = bytes,
                errorClass = error.diagnosticErrorClass(),
                errorCode = error.diagnosticErrorCode(errorCode),
            )
            targetTrace.addLast(next)
            while (targetTrace.size > MAX_TRACE_EVENTS) targetTrace.removeFirst()
            // Keep the relative origin alive even if the first event is evicted.
            traceStarts[targetId] = start
            journal.schedule(targetId) { synchronized(lock) { traces[targetId]?.toList() } }
        }
    }

    internal fun ensureProposal(
        observerId: Uuid,
        toolCallId: String,
        target: String,
        preview: String,
        reason: String,
        targetVersion: String,
        action: ConversationAction,
        scopeKey: String? = null,
    ): DebugActionProposal {
        require(preview.isNotBlank() && preview.length <= MAX_ACTION_LENGTH && reason.length <= 1024) { "Debug request is too long" }
        synchronized(lock) {
            val key = observerId to toolCallId
            proposals[key]?.let {
                require(it.action == action && it.target == target &&
                    it.preview == preview && it.targetVersion == targetVersion)
                return it
            }
            val targetId = reverseShortIds[target]
                ?.takeIf { it in grants[observerId].orEmpty() && it != observerId }
            val snapshot = requireNotNull(targetId?.let(snapshots::get))
            val proposal = DebugActionProposal(
                requestId = nextRequestId(),
                observerId = observerId,
                toolCallId = toolCallId,
                targetId = targetId,
                target = target,
                preview = preview,
                reason = reason,
                targetSnapshot = snapshot,
                createdAt = System.currentTimeMillis(),
                expiresAt = System.currentTimeMillis() + DEBUG_PROPOSAL_TTL_MS,
                targetVersion = targetVersion,
                action = action,
                scopeKey = scopeKey,
                leaseId = if (action.requiresManualSingleApproval) {
                    null
                } else {
                    scopeKey?.let { continuous.candidate(observerId, snapshot.conversationId, it) }
                },
            )
            proposals[key] = proposal
            requests[proposal.requestId] = DebugRequestRecord(
                requestId = proposal.requestId,
                observerId = observerId,
                targetId = targetId,
                target = target,
                status = DebugRequestStatus.PROPOSED,
                scopeKey = scopeKey,
                reason = reason,
                createdAt = proposal.createdAt,
                updatedAt = proposal.createdAt,
            )
            trimRequestsLocked()
            publishCardsLocked()
            return proposal
        }
    }

    internal fun proposal(observerId: Uuid, toolCallId: String): DebugActionProposal? = synchronized(lock) {
        proposals[observerId to toolCallId]
    }

    /** Atomically consumes a proposal. Only one approval/rejection can win. */
    internal fun consumeProposal(
        observerId: Uuid,
        toolCallId: String,
        approved: Boolean,
        expectedId: String? = null,
        automatic: Boolean = false,
    ): DebugActionProposal? = synchronized(lock) {
        val key = observerId to toolCallId
        val proposal = proposals[key] ?: return@synchronized null
        if (expectedId != null && proposal.requestId != expectedId) return@synchronized null
        if (automatic != (proposal.leaseId != null)) return@synchronized null
        if (requests[proposal.requestId]?.status != DebugRequestStatus.PROPOSED) return@synchronized null
        proposals.remove(key)
        publishCardsLocked()
        val timestamp = System.currentTimeMillis()
        val status = when {
            timestamp >= proposal.expiresAt -> DebugRequestStatus.STALE
            !approved -> DebugRequestStatus.DENIED
            else -> DebugRequestStatus.CONSUMED
        }
        requests[proposal.requestId] = requests.getValue(proposal.requestId).copy(
            status = status,
            continuous = automatic,
            updatedAt = timestamp,
        )
        revisions.value++
        proposal.takeUnless { status == DebugRequestStatus.STALE }
    }

    fun updateRequest(
        requestId: String,
        status: DebugRequestStatus,
        targetRequestId: String? = null,
        error: Throwable? = null,
        errorCode: String? = null,
    ): DebugRequestRecord? = synchronized(lock) {
        val current = requests[requestId] ?: return@synchronized null
        val updated = current.copy(
            status = status,
            updatedAt = System.currentTimeMillis(),
            targetRequestId = targetRequestId ?: current.targetRequestId,
            errorClass = error.diagnosticErrorClass() ?: current.errorClass,
            errorCode = error.diagnosticErrorCode(errorCode) ?: current.errorCode,
        )
        requests[requestId] = updated
        revisions.value++
        updated
    }

    fun markShown(observerId: Uuid, toolCallId: String) = synchronized(lock) {
        val proposal = proposals[observerId to toolCallId] ?: return@synchronized
        val current = requests[proposal.requestId] ?: return@synchronized
        if (current.shown || proposal.leaseId != null) return@synchronized
        requests[current.requestId] = current.copy(shown = true)
        current.targetId?.let { record(it, "approval", "ui_shown", requestId = current.requestId) }
    }

    /** Only resume the exact assistant message which paused this request. */
    fun continuation(targetId: Uuid, replyId: Uuid?): String? = synchronized(lock) {
        if (replyId == null) return@synchronized null
        requests.values.firstOrNull {
            it.targetId == targetId && it.replyId == replyId && it.execution == DebugExecution.WAITING_APPROVAL
        }?.requestId
    }

    internal fun finishUnstartedGeneration(id: String, cause: Throwable?) = synchronized(lock) {
        if (requests[id]?.execution == DebugExecution.RUNNING) {
            val state = if (cause is CancellationException) DebugExecution.CANCELLED else DebugExecution.FAILED
            progress(id, "generation_not_started", state, error = cause)
        }
    }

    fun progress(
        requestId: String?,
        stage: String,
        execution: DebugExecution = DebugExecution.RUNNING,
        replyId: Uuid? = null,
        reply: String? = null,
        result: JsonObject? = null,
        persisted: Boolean = false,
        error: Throwable? = null,
        errorCode: String? = null,
    ) {
        if (requestId == null) return
        synchronized(lock) {
            val old = requests[requestId] ?: return
            if (old.execution !in setOf(DebugExecution.NOT_STARTED, DebugExecution.RUNNING, DebugExecution.WAITING_APPROVAL)) return
            val now = System.currentTimeMillis()
            val visible = reply?.takeIf { replyId != null && execution == DebugExecution.COMPLETED }
            requests[requestId] = old.copy(
                execution = execution,
                stage = stage,
                updatedAt = now,
                startedAt = old.startedAt ?: now,
                firstOutputAt = old.firstOutputAt ?: now.takeIf { stage == "first_chunk" || stage == "provider_result" },
                toolCalls = old.toolCalls + if (stage == "tool_started") 1 else 0,
                replyId = replyId ?: old.replyId,
                persisted = persisted,
                errorClass = error.diagnosticErrorClass() ?: old.errorClass,
                errorCode = error.diagnosticErrorCode(errorCode) ?: old.errorCode,
                result = result ?: old.result,
                replyPreview = visible?.take(MAX_SHARED_REPLY_LENGTH),
                replyTruncated = (visible?.length ?: 0) > MAX_SHARED_REPLY_LENGTH,
            )
            revisions.value++
        }
    }

    suspend fun awaitConversation(observerId: Uuid, target: String, requestId: String?, waitSeconds: Int): String {
        if (requestId != null && waitSeconds > 0) {
            withTimeoutOrNull(waitSeconds.coerceAtMost(30) * 1000L) {
                revisions.first {
                    synchronized(lock) {
                        val id = authorizedTargetIdLocked(observerId, target)
                        val r = requests[requestId]
                        id == null || r == null || r.observerId != observerId || r.targetId != id ||
                            r.status != DebugRequestStatus.ACCEPTED ||
                            (r.execution != DebugExecution.RUNNING && r.execution != DebugExecution.NOT_STARTED)
                    }
                }
            }
        }
        return conversationJson(observerId, target, requestId)
    }

    // A debug input can wait behind other turns for a long time. Revoke invalidates the old receipt
    // even if the user subsequently re-authorizes the same pair of conversations.
    internal fun beginQueued(requestId: String, target: Uuid, scope: String): Boolean =
        beginQueued(sendRequestId = requestId, editRequestId = null, target = target, scope = scope)

    private val dispatchedEditReceipts = mutableSetOf<String>()

    /**
     * Validate queued send and/or diagnostic edit authorization atomically without conflating
     * edit completion receipts with send receipts or historical provenance.
     */
    internal fun beginQueued(
        sendRequestId: String?,
        editRequestId: String?,
        target: Uuid,
        scope: String,
    ): Boolean = synchronized(lock) {
        if (sendRequestId == null && editRequestId == null) return@synchronized true
        val sendReceipt = if (sendRequestId != null) {
            val receipt = requests[sendRequestId] ?: return@synchronized false
            if (receipt.targetId != target || receipt.execution != DebugExecution.RUNNING || receipt.stage != "queued" ||
                target !in grants[receipt.observerId].orEmpty() || receipt.scopeKey != scope
            ) return@synchronized false
            receipt
        } else null
        if (editRequestId != null) {
            if (editRequestId in dispatchedEditReceipts) return@synchronized false
            val editReceipt = requests[editRequestId] ?: return@synchronized false
            if (editReceipt.targetId != target || editReceipt.status != DebugRequestStatus.ACCEPTED ||
                target !in grants[editReceipt.observerId].orEmpty() || editReceipt.scopeKey != scope
            ) return@synchronized false
            if (sendReceipt != null && editReceipt.observerId != sendReceipt.observerId) return@synchronized false
        }
        if (sendRequestId != null) progress(sendRequestId, "dispatching")
        if (editRequestId != null) dispatchedEditReceipts.add(editRequestId)
        true
    }

    /** Revalidate send and diagnostic edit authorizations after any suspension before model dispatch. */
    internal fun isQueuedAuthorized(
        sendRequestId: String?,
        editRequestId: String?,
        target: Uuid,
        scope: String,
    ): Boolean = synchronized(lock) {
        if (sendRequestId == null && editRequestId == null) return@synchronized true
        val sendReceipt = if (sendRequestId != null) {
            val receipt = requests[sendRequestId] ?: return@synchronized false
            if (receipt.targetId != target || target !in grants[receipt.observerId].orEmpty() || receipt.scopeKey != scope) {
                return@synchronized false
            }
            receipt
        } else null
        if (editRequestId != null) {
            val editReceipt = requests[editRequestId] ?: return@synchronized false
            if (editReceipt.targetId != target || editReceipt.status != DebugRequestStatus.ACCEPTED ||
                target !in grants[editReceipt.observerId].orEmpty() || editReceipt.scopeKey != scope
            ) return@synchronized false
            if (sendReceipt != null && editReceipt.observerId != sendReceipt.observerId) return@synchronized false
        }
        true
    }

    fun request(requestId: String): DebugRequestRecord? = synchronized(lock) { requests[requestId] }

    fun sessionsJson(observerId: Uuid): String = synchronized(lock) {
        buildJsonObject {
            put("targets", buildJsonArray {
                snapshotsForLocked(observerId).forEach { add(snapshotJson(observerId, it)) }
            })
        }.toString()
    }

    fun conversationJson(observerId: Uuid, target: String, requestId: String?): String = synchronized(lock) {
        val targetId = authorizedTargetIdLocked(observerId, target)
        if (targetId == null) {
            return@synchronized errorJson("unknown_target", "Target is not authorized or no longer exists")
        }
        val snapshot = snapshots[targetId]
            ?: return@synchronized errorJson("unknown_target", "Target has no diagnostic snapshot")
        val request = requestId?.let(requests::get)
            ?.takeIf { it.observerId == observerId && it.targetId == targetId }
        val events = traces[targetId].orEmpty()
        val latestTurn = events.lastOrNull { it.turn != null }?.turn
        val lastError = events.lastOrNull {
            it.errorClass != null && !it.errorClass.endsWith("CancellationException") &&
                (requestId == null || (request != null && it.requestId == request.requestId))
        }
        buildJsonObject {
            put("target", snapshotJson(observerId, snapshot))
            if (lastError != null) {
                val belongsToQuery = requestId != null || (lastError.turn != null && lastError.turn == latestTurn)
                putJsonObject(if (belongsToQuery) "lastError" else "historicalError") {
                    put("turn", lastError.turn)
                    put("requestId", lastError.requestId)
                    put("at", lastError.at)
                    put("seq", lastError.seq)
                    put("phase", lastError.phase)
                    put("kind", lastError.kind)
                    put("errorClass", lastError.errorClass!!)
                    if (lastError.errorCode == null) put("errorCode", JsonNull) else put("errorCode", lastError.errorCode!!)
                }
            }
            if (request != null) put("request", requestJson(request, includeObserver = false))
            else if (requestId != null) put("error", "unknown_request")
        }.toString()
    }

    fun traceJson(observerId: Uuid, target: String, afterSeq: Long?, limit: Int): String = synchronized(lock) {
        val targetId = authorizedTargetIdLocked(observerId, target)
        if (targetId == null) {
            return@synchronized errorJson("unknown_target", "Target is not authorized or no longer exists")
        }
        val events = traces[targetId].orEmpty().toList()
        val safeLimit = limit.coerceIn(1, MAX_TRACE_EVENTS)
        val after = afterSeq ?: 0L
        val oldest = events.firstOrNull()?.seq
        buildJsonObject {
            put("target", target)
            put("afterSeq", after)
            put("truncated", oldest != null && after < oldest - 1)
            if (oldest == null) put("oldestSeq", JsonNull) else put("oldestSeq", oldest!!)
            putJsonArray("events") {
                events.asSequence()
                    .filter { it.seq > after }
                    .take(safeLimit)
                    .forEach { add(traceJson(it, traceStarts[targetId] ?: it.at)) }
            }
        }.toString()
    }

    private fun snapshotsForLocked(observerId: Uuid): List<DebugTargetSnapshot> =
        grants[observerId].orEmpty().mapNotNull { snapshots[it] }.sortedBy { it.shortId }

    private fun authorizedTargetIdLocked(observerId: Uuid, target: String): Uuid? {
        val id = reverseShortIds[target] ?: return null
        return id.takeIf { it in grants[observerId].orEmpty() }
    }

    private fun snapshotJson(observerId: Uuid, snapshot: DebugTargetSnapshot): JsonObject = buildJsonObject {
        continuous.valid(observerId, snapshot.conversationId)?.let { lease ->
            putJsonObject("continuous") {
                put("remaining", DEBUG_MAX_ACTIONS - lease.actions.size)
                put("maxPerMinute", DEBUG_PER_MINUTE)
            }
        }
        put("target", snapshot.shortId)
        put("title", snapshot.title)
        put("engine", snapshot.engine)
        put("runtimeVersion", snapshot.runtimeVersion)
        put("phase", snapshot.phase)
        put("model", snapshot.model)
        put("workspace", snapshot.workspace ?: "none")
        put("task", snapshot.task ?: "none")
        put("queue", snapshot.queueSize)
        put("awaitingApproval", snapshot.awaitingApproval)
        put("connection", snapshot.connection)
        if (snapshot.lastPersistedAt == null) put("lastPersistedAt", JsonNull) else put("lastPersistedAt", snapshot.lastPersistedAt!!)
        put("updatedAt", snapshot.updatedAt)
    }

    private fun requestJson(request: DebugRequestRecord, includeObserver: Boolean): JsonObject = buildJsonObject {
        put("requestId", request.requestId)
        put("target", request.target)
        put("status", request.status.name.lowercase()) // legacy dispatch field
        put("dispatch", request.status.name.lowercase())
        put("continuous", request.continuous)
        put("execution", request.execution.name.lowercase())
        put("stage", request.stage)
        put("persisted", request.persisted)
        put("toolCalls", request.toolCalls)
        request.result?.let { put("result", it) }
        request.startedAt?.let { start ->
            val end = if (request.execution == DebugExecution.RUNNING) System.currentTimeMillis() else request.updatedAt
            put("elapsedMs", (end - start).coerceAtLeast(0))
            request.firstOutputAt?.let { put("firstOutputMs", (it - start).coerceAtLeast(0)) }
        }
        put("reason", request.reason)
        put("createdAt", request.createdAt)
        put("updatedAt", request.updatedAt)
        if (request.targetRequestId == null) put("targetRequestId", JsonNull) else put("targetRequestId", request.targetRequestId!!)
        if (request.errorClass == null) put("errorClass", JsonNull) else put("errorClass", request.errorClass!!)
        if (request.errorCode == null) put("errorCode", JsonNull) else put("errorCode", request.errorCode)
        if (request.replyId != null) {
            put("replyId", request.replyId.toString())
            if (request.replyPreview == null) put("reply", JsonNull) else put("reply", request.replyPreview!!)
            put("replyTruncated", request.replyTruncated)
        }
        if (includeObserver) put("observer", request.observerId.toString())
    }

    private fun traceJson(event: DebugTraceEvent, startAt: Long): JsonObject = buildJsonObject {
        put("seq", event.seq)
        put("relativeMs", (event.at - startAt).coerceAtLeast(0L))
        put("phase", event.phase)
        put("kind", event.kind)
        if (event.turn == null) put("turn", JsonNull) else put("turn", event.turn!!)
        if (event.requestId == null) put("requestId", JsonNull) else put("requestId", event.requestId!!)
        if (event.count == null) put("count", JsonNull) else put("count", event.count!!)
        if (event.bytes == null) put("bytes", JsonNull) else put("bytes", event.bytes!!)
        if (event.errorClass == null) put("errorClass", JsonNull) else put("errorClass", event.errorClass!!)
        if (event.errorCode == null) put("errorCode", JsonNull) else put("errorCode", event.errorCode!!)
    }

    private fun errorJson(code: String, message: String): String = buildJsonObject {
        put("error", code)
        put("message", message)
    }.toString()

    private fun nextShortId(): String {
        while (true) {
            shortIdCounter += 1
            val candidate = "d$shortIdCounter"
            if (candidate !in reverseShortIds) return candidate
        }
    }

    private fun nextRequestId(): String {
        requestCounter += 1
        return "debug-$processTag-$requestCounter"
    }

    private fun isTrackedLocked(targetId: Uuid): Boolean =
        grants.values.any { targetId in it }

    private fun removeUntrackedTargetLocked(targetId: Uuid) {
        if (isTrackedLocked(targetId)) return
        val shortId = shortIds.remove(targetId) ?: return
        reverseShortIds.remove(shortId)
        snapshots.remove(targetId)
        requestShapes.remove(targetId)
        requestCaptures.remove(targetId)
        approvedDumps.entries.removeIf { (_, dump) -> dump.targetId == targetId }
        traces.remove(targetId)
        traceStarts.remove(targetId)
        proposals.entries.removeIf { (_, proposal) -> proposal.targetId == targetId }
        journal.delete(targetId)
    }

    private fun trimRequestsLocked() {
        while (requests.size > MAX_REQUESTS) {
            val first = requests.entries.firstOrNull() ?: return
            requests.remove(first.key)
            proposals.entries.removeIf { it.value.requestId == first.key }
        }
    }
}
