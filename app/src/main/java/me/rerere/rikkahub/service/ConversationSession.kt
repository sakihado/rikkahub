package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.HistoryActionScopes
import me.rerere.rikkahub.data.model.deleteMessage
import me.rerere.rikkahub.data.model.replyNode
import me.rerere.rikkahub.service.acp.observeRemote
import me.rerere.rikkahub.data.model.originalRows
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import me.rerere.ai.agent.LocalInvocation
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.OriginalCheckpoint
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.NodeFavoriteTarget
import me.rerere.rikkahub.data.ai.MODEL_SEARCH
import me.rerere.rikkahub.data.model.QueuedInput
import me.rerere.rikkahub.data.model.withNodeFavorite
import me.rerere.rikkahub.data.ai.SupplementTarget
import me.rerere.rikkahub.data.ai.changeCandidate
import me.rerere.rikkahub.data.ai.confirm
import me.rerere.rikkahub.data.ai.detachOriginal
import me.rerere.rikkahub.data.ai.canResumeOriginal
import me.rerere.rikkahub.data.ai.subagent.SubagentOwnership
import me.rerere.rikkahub.data.ai.owns
import me.rerere.rikkahub.data.ai.pendingOwner
import me.rerere.rikkahub.data.ai.settle
import me.rerere.rikkahub.data.ai.startOriginalTurn
import me.rerere.rikkahub.data.model.AttemptFailure
import me.rerere.rikkahub.data.model.ExecutionEnd
import me.rerere.rikkahub.data.model.HistoryCandidate
import me.rerere.rikkahub.data.model.execution
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.ModelResponse
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.model.settlement
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.subagent.SubagentActivities
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.changedAcpScope
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.withRegeneration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import me.rerere.rikkahub.service.acp.AcpPermission
import kotlin.uuid.Uuid

private const val TAG = "ConversationSession"
private const val IDLE_TIMEOUT_MS = 5_000L

enum class ConversationWriteReason { USER_EDIT, CHECKPOINT, TERMINAL, RECOVERY }

/** Ephemeral step-preparation / outbound-dispatch activity for the active original execution. */
internal data class LiveSupplementStep(
    val executionId: Uuid,
    val stepId: Uuid,
    val selectedIds: Set<Uuid>,
    val sending: Boolean,
)

/** Index repair and reference checks are independent. Cancellation still stops both. */
internal suspend fun maintainCommittedConversation(
    previous: Conversation?,
    current: Conversation,
    reconcileIndex: suspend (String) -> Boolean,
    cleanup: suspend (Set<String>) -> Boolean,
): Boolean {
    val removed = diffRemovedReferences(previous, current).excludingLive(current)
    return maintainCommittedConversation(
        current = current,
        removed = removed,
        reconcileIndex = reconcileIndex,
        reconcileReferences = { candidates ->
            candidates.attachmentUrls.isEmpty() || cleanup(candidates.attachmentUrls)
        },
    )
}

internal suspend fun maintainCommittedConversation(
    current: Conversation,
    removed: RemovedConversationReferences,
    reconcileIndex: suspend (String) -> Boolean,
    reconcileReferences: suspend (RemovedConversationReferences) -> Boolean,
): Boolean {
    val indexed = reconcileIndex(current.id.toString())
    val cleaned = reconcileReferences(removed.excludingLive(current))
    return indexed && cleaned
}

/** 会话的持久化，由 ChatService 实现 */
interface ConversationStore {
    /**
     * 落库前对会话的补全（例如绑定配置），结果同样写回内存。
     * 返回的变换在最新状态上原子执行，不能挂起。
     */
    suspend fun prepareWrite(): (Conversation) -> Conversation

    /** True when either pending FTS repair or deferred reference cleanup remains from an earlier run. */
    suspend fun hasPendingMaintenance(conversationId: Uuid): Boolean = false

    /** Stage removed references durably before the main commit so a post-commit crash can reconcile them. */
    suspend fun beforeWrite(
        conversationId: Uuid,
        removed: RemovedConversationReferences,
        reason: ConversationWriteReason,
    ): Any? = null

    /** Release any in-flight commit guard acquired by [beforeWrite]. */
    suspend fun endWrite(stageToken: Any?) {}

    /** Re-check folder membership against live storage right before publishing an initialized session. */
    suspend fun reconcileFolder(conversation: Conversation, existsInDatabase: Boolean): Uuid? =
        conversation.folderId

    /** Main transaction only. [previous] is the last committed or loaded snapshot, null for an insert. Returns the persisted snapshot. */
    suspend fun write(previous: Conversation?, current: Conversation, reason: ConversationWriteReason): Conversation

    suspend fun readQueue(id: Uuid): List<QueuedInput> = emptyList()
    suspend fun changeQueue(id: Uuid, previous: QueuedInput?, next: QueuedInput?): Unit = error("No queue store")
    suspend fun writeInput(previous: Conversation?, current: Conversation, input: QueuedInput): Conversation =
        error("No atomic handoff")

    /** Idempotent derived work. Failure here must not roll back the session's committed baseline. */
    suspend fun afterWrite(previous: Conversation?, current: Conversation, reason: ConversationWriteReason): Boolean

    suspend fun afterWrite(
        previous: Conversation?,
        current: Conversation,
        removed: RemovedConversationReferences,
        reason: ConversationWriteReason,
    ): Boolean = afterWrite(previous, current, reason)
}

/**
 * 一个会话在内存中的状态，加载之后它就是唯一的权威：所有修改都在最新状态上做变换，
 * 落库时写入内存此刻的内容，不接受外部传入的整份快照，数据库里的旧版本也不会再读回来覆盖内存。
 */
class ConversationSession(
    val id: Uuid,
    initial: Conversation,
    private val scope: CoroutineScope,
    private val store: ConversationStore,
    private val onIdle: (Uuid) -> Unit,
    private val onGenerationFinished: (Uuid, Throwable?) -> Unit = { _, _ -> },
    private val onHistoryChange: (Conversation, Conversation?) -> Unit = { _, _ -> },
) {
    // Only confirmed edits, checkpoints and terminal messages enter the write path.
    private val _committed = MutableStateFlow(initial)
    val committed: StateFlow<Conversation> = _committed.asStateFlow()
    internal val subagents = SubagentActivities()
    // Single generation writer. Missing reports count as steps but cannot calibrate later requests.
    internal val mainInputs = me.rerere.rikkahub.data.ai.context.MainInputWindow()
    internal var inputObservation: me.rerere.rikkahub.data.ai.context.InputObservation? = null
    private val _preview = MutableStateFlow<TurnPreview?>(null)
    val preview: StateFlow<TurnPreview?> = _preview.asStateFlow()
    private val _liveSupplementStep = MutableStateFlow<LiveSupplementStep?>(null)
    internal val liveSupplementStep: StateFlow<LiveSupplementStep?> = _liveSupplementStep.asStateFlow()

    // Guarded by the session monitor. Never suspend while publishing either flow.
    private var activeReply: ReplyTurn? = null
    @Volatile
    internal var baseVersion = 0L
        private set

    @Synchronized
    internal fun setSupplementStep(turn: ReplyTurn, stepId: Uuid?, selectedIds: Set<Uuid>, sending: Boolean) {
        if (activeReply !== turn || turn.settled) return
        val run = turn.target?.run ?: return
        _liveSupplementStep.value = stepId?.let { LiveSupplementStep(run.id, it, selectedIds, sending) }
    }

    /** Tool arguments cannot name a sender or mint a dispatch. Verify both the active slot and
     * its durable local call, not the provider ID or a matching historical tool card. */
    private fun currentDispatch(
        invocation: LocalInvocation, name: String, scope: String, bound: ExecutionSource,
    ): SupplementTarget? {
        val turn = activeReply ?: return null
        val site = turn.target ?: return null
        if (turn.settled || turn.incarnation != incarnation || turn.slot != jobToken || getJob()?.isActive != true ||
            invocation.replyId != site.replyId || site.run.conversationId != id ||
            !site.run.source.sameTarget(bound)) return null
        val chat = committed.value
        if (!chat.owns(site)) return null
        val call = chat.replyNode?.selectedCandidate?.calls?.get(invocation.callId) ?: return null
        if (call.retired || !call.unknown || call.dispatch?.executionId != site.run.id ||
            call.declaration.name != name || call.declaration.executionScope != scope ||
            lastWritten.replyNode?.selectedCandidate?.calls?.get(invocation.callId) != call) return null
        return site
    }

    @Synchronized
    internal fun controlledCall(
        invocation: LocalInvocation, grant: Uuid, opening: Uuid, name: String, bound: ExecutionSource,
    ): SupplementTarget? = currentDispatch(invocation, name, grant.toString(), bound)?.takeIf {
        !it.run.diagnostic && committed.value.messageNodes[it.run.position - 1].selectedId == opening
    }

    @Synchronized
    internal fun ownsSearch(turnId: String, invocation: LocalInvocation, scope: String, bound: ExecutionSource) =
        activeReply?.turnId == turnId && currentDispatch(invocation, MODEL_SEARCH, scope, bound) != null

    /** Verify real execution ownership for a delegated call without clearing display retired flags. */
    @Synchronized
    internal fun subagentOwnership(
        parentId: Uuid,
        tool: me.rerere.ai.ui.UIMessagePart.Tool,
    ): SubagentOwnership {
        val none = SubagentOwnership.NONE
        val conversation = committed.value
        val node = conversation.replyNode?.takeIf { it.selectedId == parentId } ?: return none
        val candidate = node.selectedCandidate ?: return none
        val owner = candidate.execution ?: return none
        val target = SupplementTarget(node.id, candidate.id, owner)
        if (owner.conversationId != id || !conversation.owns(target)) return none
        val callId = runCatching { Uuid.parse(tool.approvalId) }.getOrNull() ?: return none
        val call = candidate.calls[callId] ?: return none
        if (call.retired || call.result != null) return none
        val dispatch = call.dispatch
        if (dispatch != null) {
            val runId = tool.delegation?.runId ?: return none
            val turn = activeReply?.takeIf { !it.settled && it.incarnation == incarnation } ?: return none
            if (replyMessageId.value != parentId || turn.nodeId != node.id || turn.target != target) return none
            if (candidate.settlement != null) return none
            if (dispatch.executionId != owner.id || dispatch.delegateRun != runId ||
                call.approval != me.rerere.ai.ui.ToolApprovalState.Approved
            ) return none
            return SubagentOwnership.RUNNING
        }
        val reason = candidate.settlement?.reason
        if (reason == null || reason == AssistantStopReason.AWAITING_APPROVAL) {
            return SubagentOwnership.OPEN
        }
        return none
    }

    // A collector can be behind either flow. Sample both together instead of overlaying a
    // buffered chunk on a newer checkpoint, another branch or a replaced conversation.
    internal fun observeDisplay(): Flow<ConversationDisplay> = combine(committed, preview) { _, _ ->
        synchronized(this) {
            ConversationDisplay(committed.value, preview.value?.takeIf { it.baseVersion == baseVersion })
        }
    }.distinctUntilChanged()

    private val initializationMutex = Mutex()
    private val writeMutex = Mutex()

    @Volatile
    var isInitialized = false
        private set

    // Replace the existing baseline atomically, never sample an in-flight edit for a given seq.
    // Only writeMutex advances it. Slow readers can skip revisions; there is no replay buffer.
    private val written = MutableStateFlow(ConversationRevision(0, 0L, initial))
    internal val revisions = written.asStateFlow()
    private val lastWritten get() = written.value.conversation

    private fun acknowledge(current: Conversation) {
        written.value = ConversationRevision(incarnation, written.value.commitSeq + 1, current)
    }

    @Synchronized
    internal fun streamState(previewTick: Boolean, failed: Boolean) = ConversationStreamState(
        revision = written.value,
        preview = preview.value?.takeIf { it.incarnation == incarnation && it.baseVersion == baseVersion },
        isGenerating = execution.value != null,
        execution = execution.value,
        previewTick = previewTick,
        failed = failed,
    )

    // Guarded by synchronized(this): captures intermediate references added & dropped in memory between flushes.
    private var inMemoryRemoved = RemovedConversationReferences()

    // Only under writeMutex. Accumulates every removed reference across checkpoints and failed maintenance retries.
    private class PendingMaintenance(
        val firstBaseline: Conversation?,
        val removed: RemovedConversationReferences,
    )
    private var pendingMaintenance: PendingMaintenance? = null

    @Volatile
    var existsInDatabase = false
        private set

    @Volatile
    var lastFlushedAt: Long? = null
        private set

    // 每次 [replace] 加一：跨挂起点的操作据此发现会话已经被删除或整条换掉，不再把结果写进去
    @Volatile
    var incarnation = 0
        private set

    val inbox = ConversationInbox()

    /**
     * 页面切换和 SSE 重连只加载一次。[load] 返回 null 表示数据库里没有这个会话，改用 [create] 新建。
     * 加载完成前会话不接受修改，所以不会出现加载结果覆盖新内容的情况。
     */
    suspend fun initialize(
        load: suspend () -> Conversation?,
        create: suspend () -> Conversation = { throw IllegalStateException("Conversation $id not found") },
    ) {
        initializationMutex.withLock {
            if (isInitialized) return
            val loaded = load()
            val conversation = loaded ?: create()
            require(conversation.id == id)
            writeMutex.withLock {
                val exists = loaded != null
                val resolvedFolderId = store.reconcileFolder(conversation, exists)
                val initialSnapshot = if (resolvedFolderId == conversation.folderId) {
                    conversation
                } else {
                    conversation.copy(folderId = resolvedFolderId)
                }
                existsInDatabase = exists
                // Reading an existing row is not an observed write.
                lastFlushedAt = null
                val saved = if (exists) store.readQueue(id) else emptyList()
                val pending = exists && store.hasPendingMaintenance(id)
                pendingMaintenance = if (pending) {
                    PendingMaintenance(initialSnapshot, RemovedConversationReferences())
                } else {
                    null
                }
                synchronized(this) {
                    inMemoryRemoved = RemovedConversationReferences()
                    _committed.value = initialSnapshot
                    written.value = ConversationRevision(incarnation, 0L, committed.value)
                    inbox.restore(saved)
                    isInitialized = true
                }
            }
        }
    }

    /** Deleting even a single candidate can detach later answers and return their inputs.
     * Check the same committed range as a destructive retry, before publishing or flushing. */
    internal suspend fun deleteMessage(action: ConversationAction.Delete): Boolean {
        tryUpdate { current ->
            if (isGenerating || submittingMessage != null ||
                action.expectedScope != HistoryActionScopes(current).truncation) return@tryUpdate null
            current.deleteMessage(action.messageId)
        } ?: return false
        flush()
        return true
    }

    /** 在最新状态上修改会话，只改内存；需要落库时之后调用 [flush] */
    fun update(transform: (Conversation) -> Conversation): Conversation = checkNotNull(tryUpdate(transform))

    /** 同 [update]，[transform] 返回 null 表示没什么可改的，这时不修改并返回 null */
    @Synchronized
    fun tryUpdate(transform: (Conversation) -> Conversation?): Conversation? {
        check(isInitialized) { "Conversation $id is not loaded yet" }
        val before = _committed.value
        val candidate = transform(before) ?: return null
        require(candidate.id == id)
        // Invalidate a pending claim even for an away-and-back switch during a SQL write.
        val switched = !before.sameSelection(candidate)
        val next = if (switched) candidate.withRegeneration(null) else candidate
        val acp = before.config?.acp
        val changed = acp != null && before.changedAcpScope(next)
        val updated = if (changed) next.invalidateAcpBinding() else next
        val target = activeReply?.target
        val invalidated = activeReply?.settled == false && (changed || !before.sameReplyBase(updated, replyMessageId.value) ||
            target != null && !updated.owns(target))
        if (invalidated) {
            if (acp != null) getJob()?.cancel()
            remotePermission.value = null
            _liveSupplementStep.value = null
            activeReply = null
        }
        val nextState = if (invalidated && target != null) updated.detachOriginal(target) else updated
        return publishCommitted(nextState, clearPreview = invalidated || switched)
    }

    private fun Conversation.invalidateAcpBinding(): Conversation {
        val config = config ?: return this
        val acp = config.acp ?: return this
        // A new reference also invalidates a handshake that is already in the reset state.
        return copy(config = config.copy(acp = acp.invalidated()))
    }

    private fun publishCommitted(updated: Conversation, clearPreview: Boolean): Conversation {
        val before = committed.value
        inMemoryRemoved += diffRemovedReferences(before, updated)
        if (clearPreview) baseVersion++
        if (before.messageNodes !== updated.messageNodes || before.contextState.excludedMessages != updated.contextState.excludedMessages) {
            onHistoryChange(before, updated)
        }
        _committed.value = updated
        if (clearPreview) _preview.value = null
        // StateFlow keeps the old instance for an equal value. Use that very instance as the
        // flush baseline, including for no-op transformations in prepareWrite.
        return committed.value
    }

    private val remotePermission = MutableStateFlow<AcpPermission?>(null)
    internal val acpPermission = remotePermission.asStateFlow()

    @Synchronized
    internal fun offerPermission(turn: ReplyTurn, request: AcpPermission?) {
        if (activeReply === turn) remotePermission.value = request
    }

    @Synchronized
    internal fun stopPermission(request: AcpPermission): List<Job> {
        if (remotePermission.value !== request || request.decision.isCompleted) return emptyList()
        return stop(activeReply?.takeUnless { it.settled }?.slot ?: return emptyList())
    }

    @Synchronized
    internal fun selectPermission(request: AcpPermission, option: AcpPermission.Option): Boolean =
        remotePermission.value === request && activeReply?.settled == false && request.select(option)

    @Synchronized
    internal fun resetReplyId(resumeId: Uuid? = null) {
        check(activeReply == null) { "Another reply is still active" }
        _generationFailure.value = null
        _replyMessageId.value = resumeId
    }

    @Synchronized
    internal fun beginReply(turnId: String, source: Conversation, nodeId: Uuid, continuedId: Uuid?): ReplyTurn {
        check(isInitialized && activeReply?.settled != false && source.id == id &&
            source.sameReplyBase(committed.value, continuedId)
        ) {
            "Conversation changed before reply"
        }
        if (continuedId != null) {
            check(source.messageNodes.single { it.id == nodeId }.currentMessage.id == continuedId)
        }
        val turn = ReplyTurn(id, incarnation, turnId, nodeId, jobToken)
        activeReply = turn
        _replyMessageId.value = continuedId
        return turn
    }

    @Synchronized
    internal fun requireActiveReply(turn: ReplyTurn) {
        check(activeReply === turn && !turn.settled && turn.incarnation == incarnation && turn.conversationId == id) {
            "Stale reply"
        }
    }

    private fun requireReply(turn: ReplyTurn, message: UIMessage) {
        requireActiveReply(turn)
        check(message.role == MessageRole.ASSISTANT)
        val boundId = replyMessageId.value
        if (boundId == null) {
            check(committed.value.getMessageNodeByMessageId(message.id) == null) { "Duplicate reply id" }
            _replyMessageId.value = message.id
        } else {
            check(boundId == message.id) { "Reply identity changed" }
        }
    }

    @Synchronized
    internal fun showPreview(turn: ReplyTurn, message: UIMessage) {
        requireReply(turn, message)
        val visible = turn.target?.let { site ->
            currentOriginal(turn).messageNodes[site.run.position].currentMessage.withPreviewTail(message)
        } ?: message
        _preview.value = TurnPreview(id, incarnation, turn.turnId, turn.nodeId, baseVersion, visible)
    }

    @Synchronized
    internal fun reserveOriginal(
        turn: ReplyTurn, continuedId: Uuid?, source: ExecutionSource, approval: Boolean, breakpoint: Boolean,
        reasoning: me.rerere.ai.provider.ReasoningOptions? = null,
        diagnostic: Boolean = false,
        search: SearchPlan? = null,
    ): SupplementTarget {
        requireActiveReply(turn)
        check(turn.target == null)
        val (next, target) = committed.value.startOriginalTurn(turn.nodeId, continuedId, source, approval, breakpoint, diagnostic)
        turn.target = target
        if (turn.slot == jobToken) _execution.value = execution.value?.copy(source = source, reasoning = reasoning, search = search)
        _replyMessageId.value = target.replyId
        publishCommitted(next, clearPreview = true)
        return target
    }

    @Synchronized
    internal fun currentOriginal(turn: ReplyTurn): Conversation {
        requireActiveReply(turn)
        val chat = committed.value
        check(chat.owns(checkNotNull(turn.target))) { "Execution lost its branch" }
        return chat
    }

    /** Never freeze an inbox revision while its write is still reversible. */
    internal suspend fun stepSnapshot(turn: ReplyTurn): Conversation = writeMutex.withLock { currentOriginal(turn) }

    /** Serialize the change, acknowledgement and any rollback with every other flush. The session
     * monitor is held only to publish, never across IO. Keep unrelated edits made during SQL. */
    internal suspend fun commitOriginal(
        target: SupplementTarget,
        turn: ReplyTurn? = null,
        clearPreview: Boolean = false,
        change: (Conversation) -> Conversation?,
    ): Conversation? = writeMutex.withLock {
        currentCoroutineContext().ensureActive()
        val baseline = written.value
        val position = target.run.position
        val (before, staged) = synchronized(this) {
            val latest = if (turn == null) committed.value else currentOriginal(turn)
            val old = latest.pendingOwner(target) ?: return@withLock null
            val next = change(latest) ?: return@withLock null
            old to publishCommitted(next, clearPreview)
        }
        val candidate = checkNotNull(staged.messageNodes[position].selectedCandidate)
        val writeReason = if (turn == null) ConversationWriteReason.USER_EDIT else ConversationWriteReason.CHECKPOINT
        try {
            flushLocked(writeReason, {
                if (turn != null) check(currentOriginal(turn).messageNodes[position].selectedCandidate == candidate)
            })
        } catch (failure: Throwable) {
            // Post-commit cancellation or validation failure must never rewind an acknowledged write.
            if (written.value === baseline) synchronized(this) { rollbackOriginal(target, before, candidate) }
            throw failure
        }
        staged
    }

    private fun rollbackOriginal(target: SupplementTarget, before: HistoryCandidate, staged: HistoryCandidate) {
        val latest = committed.value
        val nodes = latest.messageNodes.toMutableList()
        val index = nodes.indexOfFirst { it.id == target.nodeId }
        val node = nodes.getOrNull(index) ?: return
        val candidates = node.candidates?.toMutableList() ?: return
        val slot = candidates.indexOfFirst { it.id == target.replyId }
        val current = candidates.getOrNull(slot) ?: return
        if (current.execution != target.run || current.originals.take(staged.originals.size) != staged.originals) return
        // A branch change may already have detached this exact run; preserve its end or a
        // concurrent approval, without carrying the failed delta into the next terminal flush.
        val suffix = current.originals.drop(staged.originals.size)
        val ended = suffix.filterIsInstance<ExecutionEnd>().singleOrNull()
        val returned = ended != null && ended.reason != AssistantStopReason.AWAITING_APPROVAL &&
            ended.reason != AssistantStopReason.RUNNING
        candidates[slot] = before.copy(
            originals = before.originals + suffix,
            pending = if (returned) before.pending.map { it.copy(returned = true) } else before.pending,
        )
        nodes[index] = node.copy(candidates = candidates)
        publishCommitted(latest.copy(messageNodes = nodes), clearPreview = false)
    }

    /** Never reduce the display message back into history. Only deltas cross the write barrier. */
    internal suspend fun checkpoint(
        turn: ReplyTurn,
        checkpoint: OriginalCheckpoint,
        onDurableStep: suspend (UIMessage) -> Unit,
    ) {
        val target = checkNotNull(turn.target)
        val facts = checkpoint.originals
        // Failure evidence must not erase visible text before terminal settlement.
        val saved = checkNotNull(commitOriginal(target, turn, clearPreview = facts.last() !is AttemptFailure) { latest ->
            latest.changeCandidate(turn.nodeId) { it.confirm(checkpoint) }
        })
        val confirmed = saved.messageNodes[target.run.position]
        if (facts.any { it is LocalResult || it is ModelResponse }) {
            val candidate = checkNotNull(confirmed.selectedCandidate)
            val response = facts.last().let { fact -> when (fact) {
                is ModelResponse -> fact.id
                is LocalResult -> candidate.calls.getValue(fact.callId).responseId
                else -> error("Missing response at step boundary")
            } }
            onDurableStep(candidate.originalRows().single { it.id == response })
        }
        currentCoroutineContext().ensureActive()
        val current = currentOriginal(turn).messageNodes[target.run.position]
        check(current.selectedCandidate?.originals == confirmed.selectedCandidate?.originals)
    }

    @Synchronized
    internal fun settleOriginal(turn: ReplyTurn, reason: AssistantStopReason) {
        requireActiveReply(turn)
        val target = checkNotNull(turn.target)
        val next = committed.value.changeCandidate(turn.nodeId) {
            check(it.id == target.replyId)
            it.settle(reason, preview.value?.message)
        }
        turn.settled = true
        _liveSupplementStep.value = null
        val closed = !checkNotNull(next.messageNodes[target.run.position].selectedCandidate).canResumeOriginal()
        val settled = if (closed) next.copy(contextState = next.contextState.copy(
            retain = next.contextState.retain.filterNotTo(mutableSetOf()) { it.replyId == target.replyId },
        )).withRegeneration(null) else next
        publishCommitted(settled, clearPreview = true)
    }

    /** A native backend reports a revised observation, not an adopted model step. */
    internal fun observeReply(turn: ReplyTurn, message: UIMessage, terminal: Boolean) =
        commitObservation(turn, message, terminal) { it.observeRemote(turn.nodeId, message) }

    @Synchronized
    internal fun commitObservation(
        turn: ReplyTurn, message: UIMessage, terminal: Boolean, record: (Conversation) -> Conversation,
    ) {
        requireReply(turn, message)
        check(turn.target == null)
        if (!terminal) check(preview.value?.message == message) { "Checkpoint differs from the latest agent event" }
        val next = record(committed.value)
        check(next.id == id && next.messageNodes.single { it.id == turn.nodeId }.selectedId == message.id)
        if (terminal) remotePermission.value = null
        turn.settled = terminal
        publishCommitted(next, clearPreview = true)
    }

    /** Only a terminal interruption may salvage the visible, non-executable tail. */
    @Synchronized
    internal fun interruptReply(turn: ReplyTurn, reason: AssistantStopReason): Boolean {
        if (activeReply !== turn || turn.settled) return false
        require(reason == AssistantStopReason.ERROR || reason == AssistantStopReason.CANCELLED)
        if (committed.value.config?.acp == null) {
            if (turn.target != null) settleOriginal(turn, reason) else turn.settled = true
            return true
        }
        val current = committed.value.messageNodes.lastOrNull { it.id == turn.nodeId }?.currentMessage
            ?.takeIf { it.id == replyMessageId.value }
        val visible = preview.value?.message ?: current
        if (visible == null) {
            turn.settled = true
            return true
        }
        observeReply(turn, visible.interruptedReply(current, reason), terminal = true)
        return true
    }

    internal suspend fun checkpointRemote(
        turn: ReplyTurn,
        message: UIMessage,
        onDurableStep: suspend (UIMessage) -> Unit = {},
    ) {
        currentCoroutineContext().ensureActive()
        observeReply(turn, message, terminal = false)
        val observation = checkNotNull(committed.value.replyNode?.selectedCandidate)
        fun validate(chat: Conversation) = synchronized(this) {
            requireActiveReply(turn)
            check(chat.replyNode?.id == turn.nodeId && chat.replyNode?.selectedCandidate == observation)
        }
        flush(ConversationWriteReason.CHECKPOINT, ::validate)
        onDurableStep(message)
        validate(committed.value)
    }

    /**
     * 把内存此刻的状态落库。落库串行执行，每次都读取最新状态，后执行的一定带着更新的内容；
     * 和上次落库相比没有修改，或者是还没内容的新会话时不写。
     */
    suspend fun flush(): Conversation = flush(ConversationWriteReason.USER_EDIT)

    // Make an edited draft addressable in the directory, but never create rows merely for visiting.
    internal suspend fun retainDraft(expected: Int = incarnation) {
        if (!existsInDatabase) flush(ConversationWriteReason.USER_EDIT, retainDraft = true, expectedDraft = expected)
    }

    internal suspend fun flush(
        reason: ConversationWriteReason,
        validate: (Conversation) -> Unit = {},
        retainDraft: Boolean = false,
        expectedDraft: Int = incarnation,
    ): Conversation {
        return writeMutex.withLock { flushLocked(reason, validate, retainDraft, expectedDraft) }
    }

    /** Only explicitly submitted personal input enters this lane. Waiters, authorizations and
     * running turns remain transient. The writer serializes accepted order with history/deletion. */
    internal suspend fun enqueuePersonal(
        input: QueuedInput,
        expected: Int = incarnation,
        submittedGrant: Uuid? = null,
        initialize: suspend () -> Unit = {},
    ): QueueReceipt {
        // Only the pause observed at submission may be lifted. Loading, waiting for another
        // writer and creating a draft are just as interruptible by Stop as the INSERT itself.
        val resume = synchronized(this) { if (submittingMessage == null) inbox.emptyPause() else null }
        require(input.parts.isNotEmpty())
        initialize()
        return withContext(NonCancellable) {
            writeMutex.withLock {
                check(expected == incarnation && isInitialized && !deleted)
                if (!existsInDatabase) flushLocked(ConversationWriteReason.USER_EDIT, {}, retainDraft = true)
                store.changeQueue(id, null, input)
                inbox.accepted(input, resume, submittedGrant)
            }
        }
    }

    internal suspend fun changeQueued(
        held: QueuedMessage, replacement: List<UIMessagePart>?, editor: String?, expected: Int = incarnation,
    ): QueueReceipt = writeMutex.withLock {
        check(expected == incarnation && !deleted)
        check(inbox.state.value.messages.single { it.id == held.id } == held.copy(isEditing = true))
        withContext(NonCancellable) {
            val receipt = held.durable()?.let { previous ->
                // A delegated replacement is authorized only in this process. Withdraw the
                // personal row in the same barrier; never restore remote text as personal.
                val next = if (replacement == null || editor != null) null else previous.copy(parts = replacement)
                store.changeQueue(id, previous, next)
                when {
                    replacement == null -> QueueReceipt.REMOVED
                    next == null -> QueueReceipt.TRANSIENT
                    else -> QueueReceipt.ACCEPTED
                }
            } ?: QueueReceipt.TRANSIENT
            if (replacement == null) inbox.remove(held.id) else inbox.finishEdit(held.id, replacement, editor)
            receipt
        }
    }

    /** The speculative append never becomes the baseline of a later unrelated flush on failure. */
    internal suspend fun acceptInput(
        queued: QueuedMessage, checkpoint: Boolean = false,
        beforeCommit: (suspend () -> Unit)? = null,
        transform: (Conversation) -> Conversation,
    ): Conversation = writeMutex.withLock {
        check(!deleted && isInitialized)
        if (queued.savedPersonal) check(submittingMessage === queued)
        val reason = if (checkpoint) ConversationWriteReason.CHECKPOINT else ConversationWriteReason.USER_EDIT
        try {
            // Appending an input always changes the selected branch. Apply the same invalidation
            // as tryUpdate, including add-only input in an ACP chat, *before* the SQL commit.
            flushLocked(reason, {}, input = queued, beforeCommit = beforeCommit, contextEdit = { base ->
                val next = transform(base).withRegeneration(null)
                if (next.config?.acp?.needsReset == true && next.config?.acp?.binding == null) next
                else next.invalidateAcpBinding()
            })
        } catch (failure: Throwable) {
            synchronized(this) { returnUncommitted(queued) }
            throw failure
        }
    }

    @Synchronized
    internal fun returnUncommitted(queued: QueuedMessage) {
        if (submittingMessage !== queued) return
        submittingMessage = null
        if (queued.savedPersonal && !deleted) inbox.holdUnsent(queued)
    }

    @Volatile private var deleted = false

    /** Context edits have no optimistic readers. Only a successful primary write publishes
     * the proposed projection, under the same mutex as original checkpoints and normal saves. */
    internal suspend fun writeContext(
        reason: ConversationWriteReason = ConversationWriteReason.USER_EDIT,
        retainDraft: Boolean = false,
        onAcknowledged: () -> Unit = {},
        change: (Conversation) -> Conversation,
    ) = writeMutex.withLock {
        currentCoroutineContext().ensureActive()
        check(isInitialized)
        // Only this writer can advance the revision while the barrier is held.
        val baseline = written.value
        try {
            flushLocked(reason, {}, retainDraft = retainDraft && !existsInDatabase, contextEdit = change)
        } finally {
            if (written.value !== baseline) onAcknowledged()
        }
    }

    private suspend fun flushLocked(
        reason: ConversationWriteReason,
        validate: (Conversation) -> Unit,
        retainDraft: Boolean = false,
        expectedDraft: Int = incarnation,
        contextEdit: ((Conversation) -> Conversation)? = null,
        input: QueuedMessage? = null,
        beforeCommit: (suspend () -> Unit)? = null,
    ): Conversation {
        val checkpoint = reason == ConversationWriteReason.CHECKPOINT
        if (!isInitialized) {
            check(!checkpoint) { "Cannot checkpoint an unloaded conversation" }
            return committed.value
        }
        val latest = committed.value
        if (retainDraft && (expectedDraft != incarnation || existsInDatabase)) return latest
        // A preset on a new chat is not a committed baseline for the agent.
        if (contextEdit == null && latest === lastWritten && (!(checkpoint || retainDraft) || existsInDatabase)) {
            val drained = synchronized(this) {
                inMemoryRemoved.also { inMemoryRemoved = RemovedConversationReferences() }
            }
            if (!drained.isEmpty) {
                val existing = pendingMaintenance
                pendingMaintenance = PendingMaintenance(
                    firstBaseline = if (existing != null) existing.firstBaseline else lastWritten.takeIf { existsInDatabase },
                    removed = (existing?.removed ?: RemovedConversationReferences()) + drained,
                )
            }
            validate(latest)
            if (!checkpoint) finishMaintenance(reason)
            return latest
        }
        if (input == null && !retainDraft && !existsInDatabase && latest.title.isBlank() && latest.messageNodes.isEmpty()) {
            check(!checkpoint) { "Cannot checkpoint an empty draft" }
            return latest
        }
        val prepare = store.prepareWrite()
        val (base, current) = synchronized(this) {
            val base = update(prepare)
            val candidate = contextEdit?.invoke(base) ?: base
            if (contextEdit != null && input == null) require(candidate.copy(contextState = base.contextState, chatSuggestions = base.chatSuggestions) == base)
            base to candidate
        }
        validate(current)
        val previous = lastWritten.takeIf { existsInDatabase }
        val drained = synchronized(this) {
            inMemoryRemoved.also { inMemoryRemoved = RemovedConversationReferences() }
        }
        val existing = pendingMaintenance
        val combinedRemoved = (existing?.removed ?: RemovedConversationReferences()) +
            drained + diffRemovedReferences(previous, current)
        try {
            currentCoroutineContext().ensureActive()
        } catch (e: CancellationException) {
            synchronized(this) { inMemoryRemoved = drained + inMemoryRemoved }
            throw e
        }
        val stageToken = if (!combinedRemoved.isEmpty) {
            try {
                store.beforeWrite(id, combinedRemoved, reason)
            } catch (e: CancellationException) {
                synchronized(this) { inMemoryRemoved = drained + inMemoryRemoved }
                throw e
            } catch (e: Exception) {
                try {
                    Log.w(TAG, "Cleanup staging deferred before commit: ${e.javaClass.simpleName}")
                } catch (_: Exception) {
                }
                null
            }
        } else {
            null
        }
        // No dispatcher switch or suspension between Room's acknowledgement and the baseline.
        // Carry failures across the context boundary without copying the original exception.
        val commitResult = withContext(NonCancellable) {
            try {
                runCatching {
                    beforeCommit?.invoke()
                    input?.durable()?.let { store.writeInput(previous, current, it) }
                        ?: store.write(previous, current, reason)
                }
            } finally {
                try {
                    store.endWrite(stageToken)
                } catch (_: Exception) {
                }
            }
        }
        val persisted = commitResult.onFailure {
            synchronized(this) { inMemoryRemoved = drained + inMemoryRemoved }
        }.getOrThrow()
        synchronized(this) {
            val acknowledged = if (input != null) {
                val now = committed.value
                // Metadata may have changed while SQLite was busy. Preserve the newer values,
                // never replace an already confirmed append with a stale in-memory snapshot.
                val merged = if (now === base) persisted else now.copy(
                    messageNodes = if (now.messageNodes === base.messageNodes) persisted.messageNodes else
                        now.messageNodes + persisted.messageNodes.drop(base.messageNodes.size),
                    config = if (now.config == base.config) persisted.config else now.config,
                    folderId = if (now.folderId == base.folderId) persisted.folderId else now.folderId,
                )
                // Do not invalidate the new SQL guard a second time if it is already the live one.
                val accepted = if (merged.config === persisted.config) merged else merged.invalidateAcpBinding()
                publishCommitted(accepted.withRegeneration(null), clearPreview = true)
                if (submittingMessage === input) submittingMessage = null
                if (committed.value == persisted) committed.value else persisted
            } else if (contextEdit != null) {
                // While SQL ran, the owner may have switched a branch, settled a reply,
                // edited attachments or changed unrelated metadata. Never replace that snapshot.
                val live = committed.value
                if (live.contextState.excludedMessages != persisted.contextState.excludedMessages) {
                    onHistoryChange(live, persisted)
                }
                if (live === base) {
                    _committed.value = persisted
                } else {
                    val before = base.contextState
                    val saved = persisted.contextState
                    val now = live.contextState
                    // Ordinary context writers serialize here. These fields can also be changed
                    // by synchronous history edits, reply settlement or a policy refresh.
                    val merged = saved.copy(
                        policy = if (now.policy == before.policy) saved.policy else now.policy,
                        regeneratingReplyId = now.regeneratingReplyId,
                        ignoreSignatures = now.ignoreSignatures,
                        omitted = (saved.omitted - (before.omitted - now.omitted)) + (now.omitted - before.omitted),
                        retain = (saved.retain - (before.retain - now.retain)) + (now.retain - before.retain),
                    )
                    _committed.value = live.copy(contextState = merged,
                        folderId = if (live.folderId == base.folderId) persisted.folderId else live.folderId,
                        chatSuggestions = if (live.chatSuggestions == base.chatSuggestions) persisted.chatSuggestions else live.chatSuggestions)
                }
                if (committed.value == persisted) committed.value else persisted
            } else if (persisted.folderId != current.folderId) {
                val latestAfterWrite = _committed.value
                if (latestAfterWrite === current) {
                    _committed.value = persisted
                    committed.value
                } else {
                    if (latestAfterWrite.folderId == current.folderId) {
                        _committed.value = latestAfterWrite.copy(folderId = persisted.folderId)
                    }
                    persisted
                }
            } else {
                persisted
            }
            existsInDatabase = true
            lastFlushedAt = System.currentTimeMillis()
            acknowledge(acknowledged)
        }
        pendingMaintenance = PendingMaintenance(
            firstBaseline = if (existing != null) existing.firstBaseline else previous,
            removed = combinedRemoved,
        )
        // A branch switch during SQL must stop continuation without rewinding the commit.
        validate(committed.value)
        currentCoroutineContext().ensureActive()
        if (!checkpoint) finishMaintenance(reason)
        return persisted
    }

    private suspend fun finishMaintenance(reason: ConversationWriteReason) {
        val pending = pendingMaintenance ?: return
        currentCoroutineContext().ensureActive()
        val effectiveRemoved = pending.removed.excludingLive(lastWritten)
        if (store.afterWrite(pending.firstBaseline, lastWritten, effectiveRemoved, reason)) {
            pendingMaintenance = null
        } else {
            pendingMaintenance = PendingMaintenance(pending.firstBaseline, effectiveRemoved)
        }
    }

    /** Persist folder membership before publishing memory or acknowledging a revision. */
    internal suspend fun updateFolder(
        folderId: Uuid?,
        persist: suspend (existsInDatabase: Boolean) -> Boolean,
        expectedIncarnation: Int = incarnation,
    ): Boolean = writeMutex.withLock {
        if (!isInitialized || incarnation != expectedIncarnation) return@withLock false
        val existed = existsInDatabase
        if (!persist(existed)) return@withLock false
        synchronized(this) {
            val before = _committed.value
            val updated = if (before.folderId == folderId) {
                before
            } else {
                publishCommitted(before.copy(folderId = folderId), clearPreview = false)
            }
            if (existed) {
                when {
                    lastWritten === updated -> Unit
                    lastWritten === before -> if (before !== updated) {
                        lastFlushedAt = System.currentTimeMillis()
                        acknowledge(updated)
                    }
                    lastWritten.folderId != folderId -> {
                        lastFlushedAt = System.currentTimeMillis()
                        acknowledge(lastWritten.copy(folderId = folderId))
                    }
                }
            }
        }
        true
    }

    /** Reconcile an active session after a folder deletion has already committed in SQLite. */
    internal suspend fun reconcileDeletedFolder(folderId: Uuid) {
        writeMutex.withLock {
            if (!isInitialized) return@withLock
            synchronized(this) {
                val before = _committed.value
                val updated = if (before.folderId == folderId) {
                    publishCommitted(before.copy(folderId = null), clearPreview = false)
                } else {
                    before
                }
                if (existsInDatabase) {
                    when {
                        lastWritten === updated -> Unit
                        lastWritten === before -> if (before !== updated) {
                            lastFlushedAt = System.currentTimeMillis()
                            acknowledge(updated)
                        }
                        lastWritten.folderId == folderId -> {
                            lastFlushedAt = System.currentTimeMillis()
                            acknowledge(lastWritten.copy(folderId = null))
                        }
                    }
                }
            }
        }
    }

    /** Serialize a favorite with node removal and the initial database read. A cold session
     * needs no history load (and must not start interruption recovery just for a swipe).
     * A null result is a stale list command, not a request to clear the flag. */
    internal suspend fun changeFavorite(
        nodeId: Uuid,
        expectedIncarnation: Int = incarnation,
        persist: suspend (NodeFavoriteTarget?) -> Boolean?,
    ): Boolean = initializationMutex.withLock {
        writeMutex.withLock write@{
            if (incarnation != expectedIncarnation || deleted) return@write false
            val chat = committed.value
            val target = if (isInitialized) {
                val node = chat.messageNodes.singleOrNull { it.id == nodeId } ?: return@write false
                NodeFavoriteTarget(id, chat.title, nodeId, node)
            } else null
            withContext(NonCancellable) {
                val favorite = persist(target) ?: return@withContext false
                if (target != null) synchronized(this@ConversationSession) {
                    val latest = committed.value
                    val updated = publishCommitted(latest.withNodeFavorite(nodeId, favorite), clearPreview = false)
                    if (lastWritten === latest && latest !== updated) acknowledge(updated)
                }
                true
            }
        }
    }

    /** updateConfig persists this whole column group, including edits left dirty by a failed write. */
    internal suspend fun updateConfiguration(
        transform: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
        expectedIncarnation: Int = incarnation,
    ) = updateMetadata(transform, persist, expectedIncarnation, configuration = true)

    /**
     * 只更新部分列的元数据：改内存，再按列落库，不重写消息节点。
     * 修改和落库都在 [flush] 的锁内进行，落库的先后与内存修改的先后一致。
     *
     * @param expectedIncarnation 跨挂起点的操作在开始时记下的 [incarnation]。[replace] 在同一把锁内递增它，
     * 所以在锁内比较才可靠：会话在这期间被删除或整条换掉时不写入，返回 false
     */
    internal suspend fun updateMetadata(
        transform: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
        expectedIncarnation: Int = incarnation,
        configuration: Boolean = false,
    ): Boolean {
        return writeMutex.withLock {
            if (incarnation != expectedIncarnation) return@withLock false
            val (before, updated) = synchronized(this) {
                val before = _committed.value
                before to update(transform)
            }
            // A new draft has no row to update. retainDraft() writes the entire first snapshot.
            if (!configuration || existsInDatabase) persist(updated)
            if (existsInDatabase) lastFlushedAt = System.currentTimeMillis()
            // 改之前内存和数据库一致，按列写完两边又一致了，回收时不必整份重写；
            // 之后如果又有别的修改，内存已经不是 updated 这个实例，仍然算作没落库
            if (existsInDatabase) {
                // A column write must not acknowledge dirty nodes, context or other pending edits.
                when {
                    lastWritten === updated -> Unit
                    lastWritten === before -> acknowledge(updated)
                    configuration -> {
                        val saved = lastWritten.withSavedConfiguration(updated)
                        if (saved != lastWritten) acknowledge(saved)
                    }
                    before !== updated -> acknowledge(lastWritten.withSavedColumns(before, updated))
                }
            }
            true
        }
    }

    /**
     * 整条替换会话（删除、撤销删除）：先停止并等待所有任务，在锁内改写数据库，再把内存换成与之一致的状态。
     * 页面和 SSE 仍然持有同一个会话对象，直接看到新状态，引用计数也不受影响。
     *
     * @param write 改写数据库；参数是替换前的内存状态，会话还没加载时为 null
     */
    internal suspend fun replace(
        conversation: Conversation,
        existsInDatabase: Boolean,
        write: suspend (previous: Conversation?) -> Unit,
    ) {
        require(conversation.id == id)
        cancelJobs().forEach { it.join() }
        // 正在进行的加载结束后才替换，否则加载结果会盖掉替换后的状态
        initializationMutex.withLock {
            writeMutex.withLock {
                write(committed.value.takeIf { isInitialized })
                synchronized(this) {
                    inMemoryRemoved = RemovedConversationReferences()
                    activeReply = null
                    remotePermission.value = null
                    _liveSupplementStep.value = null
                    baseVersion++
                    incarnation++
                    onHistoryChange(committed.value, null)
                    deleted = !existsInDatabase
                    submittingMessage = null
                    inbox.state.value.items.forEach { inbox.remove(it.id) }
                    subagents.clear()
                    _committed.value = conversation
                    _preview.value = null
                    acknowledge(committed.value)
                    isInitialized = true
                }
                pendingMaintenance = null
                this.existsInDatabase = existsInDatabase
                lastFlushedAt = if (existsInDatabase) System.currentTimeMillis() else null
            }
        }
        processingStatus.value = null
        _replyMessageId.value = null
        _generationFailure.value = null
    }

    // 失败和取消也必须保存已收到的内容，且保存完成前不能释放生成任务。
    internal suspend fun finishGeneration(turn: ReplyTurn? = null): Conversation = withContext(NonCancellable) {
        tryUpdate { current ->
            if (activeReply !== turn) return@tryUpdate null
            check(turn == null || turn.settled) { "Unsettled reply" }
            activeReply = null
            remotePermission.value = null
            _liveSupplementStep.value = null
            current.copy(updateAt = Instant.now())
        } ?: return@withContext committed.value
        flush(ConversationWriteReason.TERMINAL)
    }

    // 从队列取出到写入会话历史之间，附件仍需作为有效引用保留。
    @Volatile
    var submittingMessage: QueuedMessage? = null
        internal set

    // 原子引用计数
    private val refCount = AtomicInteger(0)

    // 处理状态（如 OCR 识别中）
    val processingStatus = MutableStateFlow<String?>(null)

    // 最近一轮正在写的助手消息，这一轮还没有输出时为空。重新生成较早的消息时它不在会话末尾，
    // 生成期间那个节点还可能被切到别的分支，只能按 id 找
    private val _replyMessageId = MutableStateFlow<Uuid?>(null)
    val replyMessageId: StateFlow<Uuid?> = _replyMessageId.asStateFlow()

    // Slot-owned result, not inferred from wall-clock timestamps or dismissible UI cards.
    private val _generationFailure = MutableStateFlow<ExecutionFailure?>(null)
    internal val generationFailure = _generationFailure.asStateFlow()

    @Synchronized
    internal fun recordFailure(owner: Uuid?, failure: ExecutionFailure) {
        if (owner == jobToken) _generationFailure.value = failure
    }

    // 生成任务（内聚在 session 中）
    @Volatile private var currentJob: Job? = null
    private val activeJobs = mutableSetOf<Job>()
    val isGenerating: Boolean get() = currentJob?.isActive == true

    // 任务槽里的任务在做什么；槽空着时是 null。界面靠它区分生成回复和压缩上下文
    private val _execution = MutableStateFlow<RunningExecution?>(null)
    val execution = _execution.asStateFlow()

    /**
     * 能否自动开始下一轮（收件箱派发）：任务槽空着，且这一轮没有在等工具审批。
     * 压缩也占任务槽，所以压缩期间同样不会开始。
     */
    val canStartNextTurn: Boolean
        get() = currentJob == null && !committed.value.isAwaitingToolApproval

    /** A new exclusive operation must not replace work still settling, even after cancellation. */
    internal val idleForExclusiveWork: Boolean
        @Synchronized get() = canStartNextTurn && activeReply?.settled != false && activeJobs.isEmpty() &&
            remotePermission.value == null && submittingMessage == null && inbox.state.value.items.isEmpty() &&
            subagents.state.value.values.none { it.durationMs == null }

    internal val canSwitchPreset get() = idleForExclusiveWork

    internal fun requireSwitchable() {
        check(canSwitchPreset) { "会话忙碌，请先结束生成、审批、队列及子任务" }
    }

    val isInUse: Boolean
        get() = refCount.get() > 0 || currentJob != null ||
            inbox.state.value.items.isNotEmpty()

    // 空闲检查任务
    private var idleCheckJob: Job? = null

    internal fun acquire(): Int = refCount.incrementAndGet().also {
        cancelIdleCheck()
    }

    internal fun release(): Int = refCount.decrementAndGet().also {
        if (it <= 0) scheduleIdleCheck()
    }

    // Changes once per job, not per streamed chunk. Only read while holding the session monitor.
    internal val jobToken: Uuid? get() = execution.value?.id

    @Synchronized
    internal fun executionIdFor(owner: Job): Uuid? = jobToken.takeIf { currentJob === owner }

    @Synchronized
    internal fun stop(expected: Uuid? = null): List<Job> {
        if (expected != null && expected != jobToken) return emptyList()
        onHistoryChange(committed.value, null)
        inbox.pause()
        return cancelJobs()
    }

    @Synchronized
    internal fun runningFor(opening: Uuid): Uuid? {
        val reply = activeReply ?: return null
        return jobToken?.takeIf { it == reply.slot && !reply.settled && committed.value.turnAccess().opening == opening }
    }

    /** A separately confirmed stop addresses just the observed job, never its predecessors or successors. */
    @Synchronized
    internal fun stopWork(opening: Uuid, expected: Uuid): Job? {
        if (runningFor(opening) != expected) return null
        onHistoryChange(committed.value, null)
        inbox.pause()
        return currentJob?.also { it.cancel() }
    }

    @Synchronized
    fun setJob(job: Job?, cancelPrevious: Boolean = true, activity: SessionActivity = SessionActivity.Generating) {
        val previous = currentJob
        if (job != null) _generationFailure.value = null
        currentJob = job
        if (job != null) activeJobs.add(job)
        _execution.value = job?.let { RunningExecution(Uuid.random(), activity) }
        if (cancelPrevious) previous?.cancel()
        job?.invokeOnCompletion { cause ->
            synchronized(this) {
                activeJobs.remove(job)
                // Also propagate cancellation when a queued coroutine never entered its body.
                if (!cancelPrevious && cause is CancellationException) previous?.cancel()
                // A replaced job must not clear or advance its successor.
                if (currentJob === job) {
                    currentJob = null
                    _execution.value = null
                    onGenerationFinished(id, cause)
                    if (refCount.get() <= 0) scheduleIdleCheck()
                }
            }
        }
        job?.start()
    }

    fun getJob(): Job? = currentJob

    /** 占着任务槽的任务中途换了在做的事（生成回复的中途压缩上下文）；槽空着时不改 */
    @Synchronized
    fun setActivity(activity: SessionActivity) {
        _execution.value = execution.value?.copy(activity = activity)
    }

    @Synchronized
    fun cancelJobs(): List<Job> = activeJobs.toList().also { jobs ->
        // Cancel waiters first so a predecessor finishing cannot start the next approval.
        jobs.asReversed().forEach { it.cancel() }
    }

    private fun scheduleIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            if (refCount.get() <= 0 && !isGenerating) {
                // 回收前把只改了内存的内容落库；落库失败就留在内存里，等下次释放引用或生成结束时再检查。
                // 还没落过库的会话不在这里新建：只打开过、没发过消息的新会话不该留下记录
                try {
                    if (existsInDatabase) flush()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to persist conversation $id before eviction", e)
                    return@launch
                }
                onIdle(id)
            }
        }
    }

    private fun cancelIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = null
    }

    @Synchronized
    fun cleanup() {
        activeReply = null
        _liveSupplementStep.value = null
        _preview.value = null
        currentJob = null
        _execution.value = null
        cancelJobs()
        subagents.clear()
        idleCheckJob?.cancel()
        idleCheckJob = null
    }
}

/** The slot, not a persisted attempt, pending approval or next-turn selection. */
data class RunningExecution internal constructor(
    val id: Uuid,
    val activity: SessionActivity,
    val source: ExecutionSource? = null,
    val reasoning: me.rerere.ai.provider.ReasoningOptions? = null,
    val search: SearchPlan? = null,
)

/** 会话任务槽里的任务类型 */
enum class SessionActivity {
    /** 生成回复：发送、重新生成、审批后继续 */
    Generating,

    /** 压缩上下文：手动或自动 */
    Compressing,
}

internal suspend fun afterPreviousGeneration(previous: Job?, block: suspend () -> Unit) {
    try {
        previous?.join()
        block()
    } catch (e: CancellationException) {
        previous?.cancel()
        withContext(NonCancellable) { previous?.join() }
        throw e
    }
}
