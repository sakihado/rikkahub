package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.ArrayDeque
import kotlin.uuid.Uuid

private const val MAX_TRACE_EVENTS = 256
private const val MAX_TARGETS = 32
private const val MAX_REQUESTS = 128
private const val MAX_SEND_TEXT_LENGTH = 32 * 1024
private const val MAX_SHARED_REPLY_LENGTH = 8 * 1024
private const val DEBUG_PROPOSAL_TTL_MS = 10 * 60 * 1000L

const val DEBUG_SESSIONS_TOOL_NAME = "debug_sessions"
const val DEBUG_CONVERSATION_TOOL_NAME = "debug_conversation"
const val DEBUG_TRACE_TOOL_NAME = "debug_trace"
const val DEBUG_SEND_REQUEST_TOOL_NAME = "debug_send_request"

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
    val connection: String = "local-provider",
    val lastPersistedAt: Long? = null,
    val version: Long = 0,
    val updatedAt: Long = System.currentTimeMillis(),
)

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
    proposal: DebugSendProposal,
    actualTargetId: Uuid?,
    authorized: Boolean,
    persisted: Boolean,
    modelAvailable: Boolean,
    busy: Boolean,
    currentVersion: Long?,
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
        return DebugDispatchResult.Rejected(DebugRequestStatus.BUSY, "Target is busy, paused, queued, or awaiting approval")
    }
    if (proposal.targetVersion == null || currentVersion != proposal.targetVersion) {
        return DebugDispatchResult.Rejected(DebugRequestStatus.STALE, "Target state changed after approval")
    }
    return try {
        dispatch()
        DebugDispatchResult.Accepted
    } catch (e: Exception) {
        DebugDispatchResult.Rejected(DebugRequestStatus.FAILED, "Target rejected the approved debug input")
    }
}

data class DebugSendProposal(
    val requestId: String,
    val observerId: Uuid,
    val toolCallId: String,
    val targetId: Uuid?,
    val target: String,
    val text: String,
    val reason: String,
    val shareReply: Boolean,
    val targetSnapshot: DebugTargetSnapshot?,
    val createdAt: Long,
    val expiresAt: Long,
    val targetVersion: Long?,
)

data class DebugRequestRecord(
    val requestId: String,
    val observerId: Uuid,
    val targetId: Uuid?,
    val target: String,
    val status: DebugRequestStatus,
    val reason: String,
    val shareReply: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val targetRequestId: String? = null,
    val errorClass: String? = null,
    val replyPreview: String? = null,
    val replyTruncated: Boolean = false,
)

/**
 * In-process diagnostics registry.
 *
 * It deliberately knows nothing about ChatService or model providers. ChatService publishes safe
 * snapshots/events; local tools only read this registry. Grants are process-scoped by design.
 */
class ChatDiagnostics(
    private val scope: CoroutineScope,
    diagnosticsDir: () -> File,
) {
    private val diagnosticsDir by lazy(diagnosticsDir)
    private val lock = Any()
    private val grants = mutableMapOf<Uuid, MutableSet<Uuid>>()
    private val shortIds = mutableMapOf<Uuid, String>()
    private val reverseShortIds = mutableMapOf<String, Uuid>()
    private val snapshots = mutableMapOf<Uuid, DebugTargetSnapshot>()
    private val traces = mutableMapOf<Uuid, ArrayDeque<DebugTraceEvent>>()
    private val traceStarts = mutableMapOf<Uuid, Long>()
    private val proposals = mutableMapOf<Pair<Uuid, String>, DebugSendProposal>()
    private val requests = LinkedHashMap<String, DebugRequestRecord>()
    private var shortIdCounter = 0
    private var requestCounter = 0
    private var traceCounter = 0L
    private var turnCounter = 0L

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
            grants[observerId]?.let { targets ->
                targets.remove(targetId)
                if (targets.isEmpty()) grants.remove(observerId)
            }
            removeUntrackedTargetLocked(targetId)
        }
    }

    fun revokeConversation(conversationId: Uuid) {
        synchronized(lock) {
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
            removeUntrackedTargetLocked(conversationId)
        }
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
            snapshots[snapshot.conversationId] = snapshot.copy(shortId = shortId)
        }
    }

    fun nextTurnToken(): String = synchronized(lock) {
        turnCounter += 1
        "t$turnCounter"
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
        val event = synchronized(lock) {
            if (!isTrackedLocked(targetId)) return
            traceCounter += 1
            val now = System.currentTimeMillis()
            val start = traceStarts.getOrPut(targetId) { now }
            val targetTrace = traces.getOrPut(targetId) { ArrayDeque() }
            val next = DebugTraceEvent(
                seq = traceCounter,
                at = now,
                phase = phase,
                kind = kind,
                turn = turn,
                requestId = requestId,
                count = count,
                bytes = bytes,
                errorClass = error?.javaClass?.simpleName,
                errorCode = errorCode,
            )
            targetTrace.addLast(next)
            while (targetTrace.size > MAX_TRACE_EVENTS) targetTrace.removeFirst()
            // Keep the relative origin alive even if the first event is evicted.
            traceStarts[targetId] = start
            next
        }
        appendEventAsync(targetId, event)
    }

    fun ensureProposal(
        observerId: Uuid,
        toolCallId: String,
        target: String,
        text: String,
        reason: String,
        shareReply: Boolean,
    ): DebugSendProposal {
        require(text.length <= MAX_SEND_TEXT_LENGTH) { "Debug request is too long" }
        synchronized(lock) {
            val key = observerId to toolCallId
            proposals[key]?.let { return it }
            val targetId = reverseShortIds[target]
                ?.takeIf { it in grants[observerId].orEmpty() && it != observerId }
            val snapshot = targetId?.let(snapshots::get)
            val proposal = DebugSendProposal(
                requestId = nextRequestId(),
                observerId = observerId,
                toolCallId = toolCallId,
                targetId = targetId,
                target = target,
                text = text,
                reason = reason,
                shareReply = shareReply,
                targetSnapshot = snapshot,
                createdAt = System.currentTimeMillis(),
                expiresAt = System.currentTimeMillis() + DEBUG_PROPOSAL_TTL_MS,
                targetVersion = snapshot?.version,
            )
            proposals[key] = proposal
            requests[proposal.requestId] = DebugRequestRecord(
                requestId = proposal.requestId,
                observerId = observerId,
                targetId = targetId,
                target = target,
                status = DebugRequestStatus.PROPOSED,
                reason = reason,
                shareReply = shareReply,
                createdAt = proposal.createdAt,
                updatedAt = proposal.createdAt,
            )
            trimRequestsLocked()
            return proposal
        }
    }

    fun proposal(observerId: Uuid, toolCallId: String): DebugSendProposal? = synchronized(lock) {
        proposals[observerId to toolCallId]
    }

    /** Atomically consumes a proposal. Only one approval/rejection can win. */
    fun consumeProposal(
        observerId: Uuid,
        toolCallId: String,
        shareReply: Boolean,
    ): DebugSendProposal? = synchronized(lock) {
        val key = observerId to toolCallId
        val proposal = proposals[key] ?: return@synchronized null
        if (requests[proposal.requestId]?.status != DebugRequestStatus.PROPOSED) return@synchronized null
        proposals.remove(key)
        val timestamp = System.currentTimeMillis()
        val status = if (timestamp >= proposal.expiresAt) DebugRequestStatus.STALE else DebugRequestStatus.CONSUMED
        requests[proposal.requestId] = requests.getValue(proposal.requestId).copy(
            status = status,
            shareReply = shareReply,
            updatedAt = timestamp,
        )
        proposal.takeUnless { status == DebugRequestStatus.STALE }?.copy(shareReply = shareReply)
    }

    fun updateRequest(
        requestId: String,
        status: DebugRequestStatus,
        targetRequestId: String? = null,
        error: Throwable? = null,
        replyPreview: String? = null,
    ): DebugRequestRecord? = synchronized(lock) {
        val current = requests[requestId] ?: return@synchronized null
        val normalizedReply = replyPreview?.take(MAX_SHARED_REPLY_LENGTH)
        val updated = current.copy(
            status = status,
            updatedAt = System.currentTimeMillis(),
            targetRequestId = targetRequestId ?: current.targetRequestId,
            errorClass = error?.javaClass?.simpleName ?: current.errorClass,
            replyPreview = normalizedReply ?: current.replyPreview,
            replyTruncated = (replyPreview?.length?.let { it > MAX_SHARED_REPLY_LENGTH } == true) || current.replyTruncated,
        )
        requests[requestId] = updated
        updated
    }

    fun request(requestId: String): DebugRequestRecord? = synchronized(lock) { requests[requestId] }

    fun sessionsJson(observerId: Uuid): String = synchronized(lock) {
        buildJsonObject {
            put("targets", buildJsonArray {
                snapshotsForLocked(observerId).forEach { add(snapshotJson(it)) }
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
        val lastError = traces[targetId].orEmpty().lastOrNull { it.errorClass != null }
        buildJsonObject {
            put("target", snapshotJson(snapshot))
            if (lastError != null) {
                putJsonObject("lastError") {
                    put("seq", lastError.seq)
                    put("phase", lastError.phase)
                    put("kind", lastError.kind)
                    put("errorClass", lastError.errorClass!!)
                    if (lastError.errorCode == null) put("errorCode", JsonNull) else put("errorCode", lastError.errorCode!!)
                }
            }
            if (request != null) put("request", requestJson(request, includeObserver = false))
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

    private fun snapshotJson(snapshot: DebugTargetSnapshot): JsonObject = buildJsonObject {
        put("target", snapshot.shortId)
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
        put("status", request.status.name.lowercase())
        put("reason", request.reason)
        put("shareReply", request.shareReply)
        put("createdAt", request.createdAt)
        put("updatedAt", request.updatedAt)
        if (request.targetRequestId == null) put("targetRequestId", JsonNull) else put("targetRequestId", request.targetRequestId!!)
        if (request.errorClass == null) put("errorClass", JsonNull) else put("errorClass", request.errorClass!!)
        if (request.shareReply) {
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
        return "debug-$requestCounter"
    }

    private fun isTrackedLocked(targetId: Uuid): Boolean =
        grants.values.any { targetId in it }

    private fun removeUntrackedTargetLocked(targetId: Uuid) {
        if (isTrackedLocked(targetId)) return
        val shortId = shortIds.remove(targetId) ?: return
        reverseShortIds.remove(shortId)
        snapshots.remove(targetId)
        traces.remove(targetId)
        traceStarts.remove(targetId)
        proposals.entries.removeIf { (_, proposal) -> proposal.targetId == targetId }
        File(diagnosticsDir, "$shortId.jsonl").delete()
    }

    private fun trimRequestsLocked() {
        while (requests.size > MAX_REQUESTS) {
            val first = requests.entries.firstOrNull() ?: return
            requests.remove(first.key)
            proposals.entries.removeIf { it.value.requestId == first.key }
        }
    }

    private fun appendEventAsync(targetId: Uuid, event: DebugTraceEvent) {
        val shortId = synchronized(lock) { shortIds[targetId] } ?: return
        val line = traceJson(event, synchronized(lock) { traceStarts[targetId] ?: event.at }).toString()
        scope.launch(Dispatchers.IO) {
            runCatching {
                diagnosticsDir.mkdirs()
                File(diagnosticsDir, "$shortId.jsonl").appendText(line + "\n")
            }
        }
    }
}

