package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.HistoryActionScopes
import me.rerere.rikkahub.data.ai.prefixKey
import me.rerere.rikkahub.data.model.deleteMessage
import me.rerere.rikkahub.data.model.recoverInterruptedTurn
import me.rerere.rikkahub.data.model.replyNode
import me.rerere.rikkahub.service.acp.observeRemote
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
import me.rerere.ai.core.Tool
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ExecutionSource
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.MessageNode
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

/** Ephemeral step-preparation / outbound-dispatch activity for the active original execution. */
internal data class LiveSupplementStep(
    val executionId: Uuid,
    val stepId: Uuid,
    val selectedIds: Set<Uuid>,
    val sending: Boolean,
)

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
    private val configuration: ConversationConfigurationSource = ConversationConfigurationSource { { it } },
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
        if (!ownsReply(turn)) return
        val run = turn.target?.run ?: return
        _liveSupplementStep.value = stepId?.let { LiveSupplementStep(run.id, it, selectedIds, sending) }
    }

    /** Slot, selected execution and acknowledged dispatch are distinct proofs. An approval may
     * start a new execution of the same candidate; never use the declaring run as its dispatcher. */
    private fun currentDispatch(
        replyId: Uuid, callId: Uuid, name: String, scope: String?,
    ): SupplementTarget? {
        val turn = activeReply ?: return null
        val site = turn.target ?: return null
        if (!ownsReply(turn) || getJob()?.isActive != true || replyId != site.replyId ||
            replyMessageId.value != replyId || site.run.conversationId != id) return null
        val chat = committed.value
        if (!chat.owns(site)) return null
        val candidate = chat.pendingOwner(site) ?: return null
        val call = candidate.calls[callId] ?: return null
        if (candidate.settlement != null || call.retired || !call.unknown || call.dispatch?.executionId != site.run.id ||
            call.declaration.name != name || call.declaration.executionScope != scope ||
            lastWritten.pendingOwner(site)?.calls?.get(callId) != call) return null
        return site
    }

    private fun currentDispatch(
        invocation: LocalInvocation, name: String, scope: String?, bound: ExecutionSource,
    ) = currentDispatch(invocation.replyId, invocation.callId, name, scope)?.takeIf { it.run.source.sameTarget(bound) }

    /** Only the final, filtered table gets this guard. The child uses its own read-only table. */
    internal fun bindDispatch(turnId: String, bound: ExecutionSource, tools: List<Tool>) = tools.map { tool ->
        tool.copy(execute = { input ->
            val invocation = checkNotNull(currentCoroutineContext()[LocalInvocation])
            synchronized(this) {
                check(activeReply?.turnId == turnId &&
                    currentDispatch(invocation, tool.name, tool.executionScope, bound) != null) { "Stale tool dispatch" }
            }
            tool.execute(input)
        })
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
            if (currentDispatch(parentId, callId, tool.toolName, tool.executionScope) != target ||
                dispatch.delegateRun != runId || call.approval != me.rerere.ai.ui.ToolApprovalState.Approved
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

    /** Called inside the attachment copy guard. A staged result may still roll back. Never
     * switch to another candidate, or export a provisional result, while a write is suspended. */
    @Synchronized
    internal fun forkSource(messageId: Uuid, expectedPrefix: String?): Conversation {
        val prefix = committed.value.prefixKey(messageId)
            ?: throw ConversationRejected.Missing("Message not found on this branch")
        if (!existsInDatabase || deleted || expectedPrefix != null && prefix != expectedPrefix ||
            lastWritten.prefixKey(messageId) != prefix) {
            throw ConversationRejected.Stale("Branch not confirmed for fork")
        }
        return lastWritten
    }

    @Synchronized
    internal fun liveAttachmentUrls(): Set<String> {
        val pending = inbox.state.value.messages + listOfNotNull(submittingMessage)
        return committed.value.attachmentUrls() + pending.flatMap { it.parts }.localFileUrls()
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
    private var pendingMaintenance: RemovedConversationReferences? = null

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

    private suspend fun loadStored(): Conversation? {
        val row = store.read(id) ?: return null
        val bound = configuration.snapshot()(row)
        val recovered = bound.recoverInterruptedTurn()
        if (recovered !== bound) {
            val removed = diffRemovedReferences(row, recovered)
            return withContext(NonCancellable) {
                store.write(ConversationWrite(row, recovered, ConversationWriteReason.RECOVERY, removed))
            }
        }
        if (bound !== row) store.saveConfiguration(bound)
        return bound
    }

    /**
     * 页面切换和 SSE 重连只加载一次。[load] 返回 null 表示数据库里没有这个会话，改用 [create] 新建。
     * 加载完成前会话不接受修改，所以不会出现加载结果覆盖新内容的情况。
     */
    suspend fun initialize(
        load: suspend () -> Conversation? = ::loadStored,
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
                pendingMaintenance = if (exists && maintenanceOr(true) { store.hasPendingMaintenance(id) }) {
                    RemovedConversationReferences()
                } else null
                synchronized(this) {
                    inMemoryRemoved = RemovedConversationReferences()
                    _committed.value = initialSnapshot
                    written.value = ConversationRevision(incarnation, 0L, committed.value)
                    inbox.restore(saved)
                    isInitialized = true
                }
                if (pendingMaintenance != null) finishMaintenance()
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
            clearPermission()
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
        // flush baseline, including for no-op configuration resolution.
        return committed.value
    }

    private val review = me.rerere.rikkahub.service.acp.AcpReview()
    private val remotePermission = MutableStateFlow<AcpPermission?>(null)
    internal val acpPermission = remotePermission.asStateFlow()

    private fun clearPermission() {
        review.offer(null)
        remotePermission.value = null
    }

    @Synchronized
    internal fun offerPermission(turn: ReplyTurn, request: AcpPermission?): kotlinx.coroutines.Deferred<AcpPermission.Option>? {
        if (activeReply !== turn) return null
        val answer = review.offer(request)
        remotePermission.value = request
        return answer
    }

    @Synchronized
    internal fun stopPermission(request: AcpPermission): List<Job> {
        if (remotePermission.value !== request || !review.pending(request)) return emptyList()
        return stop(activeReply?.takeUnless { it.settled }?.slot ?: return emptyList())
    }

    @Synchronized
    internal fun selectPermission(request: AcpPermission, option: AcpPermission.Option): Boolean =
        remotePermission.value === request && activeReply?.settled == false && review.select(request, option)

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

    // A cancelled job may still settle its own slot, but cannot dispatch or write through a successor.
    private fun ownsReply(turn: ReplyTurn) = activeReply === turn && !turn.settled &&
        turn.incarnation == incarnation && turn.conversationId == id && turn.slot == jobToken

    @Synchronized
    internal fun requireActiveReply(turn: ReplyTurn) {
        check(ownsReply(turn)) {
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
        val position = target.run.position
        val (before, staged) = synchronized(this) {
            val latest = if (turn == null) committed.value else currentOriginal(turn)
            if (latest.pendingOwner(target) == null) return@withLock null
            val next = change(latest) ?: return@withLock null
            latest.messageNodes[position] to publishCommitted(next, clearPreview)
        }
        flushOriginal(before, staged.messageNodes[position], turn)
        staged
    }

    /** Decide under the writer, not before queuing a flush. No other save can acknowledge a
     * failed decision. Capture the branch version at publication, never after a suspended write. */
    internal suspend fun commitApproval(change: (Conversation) -> Conversation?): ReplyClaim? = writeMutex.withLock {
        currentCoroutineContext().ensureActive()
        val (before, claim) = synchronized(this) {
            val node = committed.value.replyNode ?: return@withLock null
            tryUpdate(change) ?: return@withLock null
            node to claimReply()
        }
        flushOriginal(before, claim.node)
        claim
    }

    /** Called with writeMutex held, including rollback. A post-commit cancellation or stale
     * continuation cannot rewind the write (especially a consumed diagnostic approval). */
    private suspend fun flushOriginal(before: MessageNode, staged: MessageNode, turn: ReplyTurn? = null) {
        val baseline = written.value
        val reason = if (turn == null) ConversationWriteReason.USER_EDIT else ConversationWriteReason.CHECKPOINT
        try {
            flushLocked(reason, {
                if (turn != null) check(currentOriginal(turn).pendingOwner(checkNotNull(turn.target)) == staged.selectedCandidate)
            })
        } catch (failure: Throwable) {
            if (written.value === baseline) synchronized(this) { rollbackOriginal(before, staged) }
            throw failure
        }
    }

    private fun rollbackOriginal(oldNode: MessageNode, stagedNode: MessageNode) {
        val latest = committed.value
        val nodes = latest.messageNodes.toMutableList()
        val index = nodes.indexOfFirst { it.id == oldNode.id }
        val node = nodes.getOrNull(index) ?: return
        val before = oldNode.selectedCandidate
        if (before == null) {
            // Aggregate cards have no original log. Only restore the affected reply's parts,
            // even if the selection or translation changed while the writer was suspended.
            if (node.candidates != null) return
            val staged = stagedNode.currentMessage
            val current = node.messages.singleOrNull { it.id == staged.id && it.parts == staged.parts } ?: return
            publishCommitted(latest.upsertMessage(node.id, current.copy(parts = oldNode.currentMessage.parts)), clearPreview = false)
            return
        }
        val staged = checkNotNull(stagedNode.selectedCandidate)
        val candidates = node.candidates?.toMutableList() ?: return
        val slot = candidates.indexOfFirst { it.id == before.id }
        val current = candidates.getOrNull(slot) ?: return
        if (current.execution != before.execution || current.originals.take(staged.originals.size) != staged.originals) return
        // Preserve concurrent metadata and any end recorded when the branch detached.
        val suffix = current.originals.drop(staged.originals.size)
        val ended = suffix.filterIsInstance<ExecutionEnd>().singleOrNull()
        val returned = ended != null && ended.reason != AssistantStopReason.AWAITING_APPROVAL &&
            ended.reason != AssistantStopReason.RUNNING
        candidates[slot] = current.copy(
            originals = before.originals + suffix,
            pending = when {
                staged.pending == before.pending -> current.pending
                returned -> before.pending.map { it.copy(returned = true) }
                else -> before.pending
            },
        )
        nodes[index] = node.copy(candidates = candidates)
        publishCommitted(latest.copy(messageNodes = nodes), clearPreview = false)
    }

    /** Never reduce the display message back into history. Only deltas cross the write barrier. */
    internal suspend fun checkpoint(
        turn: ReplyTurn,
        checkpoint: OriginalCheckpoint,
        onDurableStep: suspend (DurableStep) -> Unit,
    ) {
        val target = checkNotNull(turn.target)
        val facts = checkpoint.originals
        // Failure evidence must not erase visible text before terminal settlement.
        val saved = checkNotNull(commitOriginal(target, turn, clearPreview = facts.last() !is AttemptFailure) { latest ->
            latest.changeCandidate(turn.nodeId) { it.confirm(checkpoint) }
        })
        val confirmed = saved.messageNodes[target.run.position]
        for (fact in facts) when (fact) {
            is ModelResponse -> onDurableStep(DurableStep.Response(
                target.replyId, fact.id, fact.stepId, fact.lastUsage, fact.windowKey,
            ))
            is LocalResult -> onDurableStep(DurableStep.Result(target.replyId, fact.callId))
            else -> Unit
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
        if (terminal) clearPermission()
        turn.settled = terminal
        publishCommitted(next, clearPreview = true)
    }

    /** Only a terminal interruption may salvage the visible, non-executable tail. */
    @Synchronized
    internal fun interruptReply(turn: ReplyTurn, reason: AssistantStopReason): Boolean {
        if (!ownsReply(turn)) return false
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
        onRemoteCheckpoint: suspend () -> Unit = {},
    ) {
        currentCoroutineContext().ensureActive()
        observeReply(turn, message, terminal = false)
        val observation = checkNotNull(committed.value.replyNode?.selectedCandidate)
        fun validate(chat: Conversation) = synchronized(this) {
            requireActiveReply(turn)
            check(chat.replyNode?.id == turn.nodeId && chat.replyNode?.selectedCandidate == observation)
        }
        flush(ConversationWriteReason.CHECKPOINT, ::validate)
        onRemoteCheckpoint()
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

    @Volatile internal var deleted = false
        private set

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
        if (retainDraft && (deleted || expectedDraft != incarnation || existsInDatabase)) return latest
        // A preset on a new chat is not a committed baseline for the agent.
        if (contextEdit == null && latest === lastWritten && (!(checkpoint || retainDraft) || existsInDatabase)) {
            val drained = synchronized(this) {
                inMemoryRemoved.also { inMemoryRemoved = RemovedConversationReferences() }
            }
            if (!drained.isEmpty) {
                pendingMaintenance = (pendingMaintenance ?: RemovedConversationReferences()) + drained
            }
            validate(latest)
            if (!checkpoint) finishMaintenance()
            return latest
        }
        if (input == null && !retainDraft && !existsInDatabase && latest.title.isBlank() && latest.messageNodes.isEmpty()) {
            check(!checkpoint) { "Cannot checkpoint an empty draft" }
            return latest
        }
        val prepare = configuration.snapshot()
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
        val removed = (pendingMaintenance ?: RemovedConversationReferences()) + drained +
            diffRemovedReferences(previous, current)
        val request = ConversationWrite(previous, current, reason, removed, input?.durable(), beforeCommit)
        val persisted = try {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) { runCatching { store.write(request) } }.getOrThrow()
        } catch (failure: Throwable) {
            synchronized(this) { inMemoryRemoved = drained + inMemoryRemoved }
            throw failure
        }
        // Confirm exactly the transaction, not the latest (possibly dirtier) memory snapshot.
        synchronized(this) {
            val now = committed.value
            val merged = persisted.mergeAfterWrite(base, now, input != null)
            if (input != null) {
                val accepted = if (merged.config === persisted.config) merged else merged.invalidateAcpBinding()
                publishCommitted(accepted.withRegeneration(null), clearPreview = true)
                if (submittingMessage === input) submittingMessage = null
            } else if (merged !== now) {
                publishCommitted(merged, clearPreview = false)
            }
            existsInDatabase = true
            confirmWrite(persisted)
        }
        pendingMaintenance = removed
        // A branch switch during SQL must stop continuation without rewinding the commit.
        validate(committed.value)
        currentCoroutineContext().ensureActive()
        if (!checkpoint) finishMaintenance()
        return persisted
    }

    private suspend fun finishMaintenance() {
        val pending = pendingMaintenance ?: return
        currentCoroutineContext().ensureActive()
        val effective = pending.excludingLive(lastWritten)
        val complete = maintenanceOr(false) { store.afterWrite(lastWritten, effective) }
        pendingMaintenance = if (complete) null else effective
    }

    // Also used by partial saves: the column operation must be applied to the previous SQL
    // baseline, never to a snapshot containing unrelated unsaved history or metadata.
    private fun confirmWrite(saved: Conversation) {
        lastFlushedAt = System.currentTimeMillis()
        acknowledge(committed.value.takeIf { it == saved } ?: saved)
    }

    private fun applyColumn(change: (Conversation) -> Conversation) {
        val latest = committed.value
        val updated = publishCommitted(change(latest), clearPreview = false)
        if (!existsInDatabase) return
        val saved = if (lastWritten === latest) updated else change(lastWritten)
        if (saved != lastWritten) confirmWrite(saved)
    }

    /** Persist folder membership before publishing memory or acknowledging a revision. */
    internal suspend fun updateFolder(
        folderId: Uuid?,
        persist: suspend (existsInDatabase: Boolean) -> Boolean,
        expectedIncarnation: Int = incarnation,
    ): Boolean = writeMutex.withLock {
        if (!isInitialized || incarnation != expectedIncarnation) return@withLock false
        withContext(NonCancellable) {
            if (!persist(existsInDatabase)) return@withContext false
            synchronized(this@ConversationSession) { applyColumn { it.copy(folderId = folderId) } }
            true
        }
    }

    /** Reconcile an active session after a folder deletion has already committed in SQLite. */
    internal suspend fun reconcileDeletedFolder(folderId: Uuid) {
        writeMutex.withLock {
            if (!isInitialized) return@withLock
            synchronized(this) {
                applyColumn { if (it.folderId == folderId) it.copy(folderId = null) else it }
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
                    applyColumn { it.withNodeFavorite(nodeId, favorite) }
                }
                true
            }
        }
    }

    internal suspend fun setTitle(
        title: String,
        expectedIncarnation: Int = incarnation,
        source: Conversation? = null,
        persist: suspend (String) -> Unit,
    ) = updateMetadata(expectedIncarnation, { current ->
        current.takeIf { source == null || it.title == source.title && it.messageNodes == source.messageNodes }
            ?.copy(title = title)
    }, { persist(it.title) }) { saved ->
        copy(title = saved.title)
    }

    internal suspend fun setSuggestions(
        suggestions: List<String>,
        expectedIncarnation: Int = incarnation,
        source: Conversation? = null,
        persist: suspend (List<String>) -> Unit,
    ) = updateMetadata(expectedIncarnation, { current ->
        current.takeIf { source == null || it.messageNodes == source.messageNodes }
            ?.copy(chatSuggestions = suggestions)
    }, { persist(it.chatSuggestions) }) { saved ->
        copy(chatSuggestions = saved.chatSuggestions)
    }

    internal suspend fun togglePinned(persist: suspend (Boolean) -> Unit) =
        updateMetadata(incarnation, { it.copy(isPinned = !it.isPinned) }, { persist(it.isPinned) }) { saved ->
            copy(isPinned = saved.isPinned)
        }

    /** updateConfig persists this whole column group, including edits left dirty by a failed write. */
    internal suspend fun updateConfiguration(
        transform: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
        expectedIncarnation: Int = incarnation,
    ) = updateMetadata(expectedIncarnation, transform, persist, Conversation::withSavedConfiguration)

    /** Apply the SQL assignment to the acknowledged row, not a diff of two optimistic values.
     * In particular, retrying a failed assignment can leave the live value unchanged. */
    private suspend fun updateMetadata(
        expectedIncarnation: Int,
        transform: (Conversation) -> Conversation?,
        persist: suspend (Conversation) -> Unit,
        savedColumns: Conversation.(Conversation) -> Conversation,
    ): Boolean = writeMutex.withLock {
        if (incarnation != expectedIncarnation || deleted) return@withLock false
        // Recheck the destination atomically with publication, after waiting behind other writes.
        val updated = tryUpdate(transform) ?: return@withLock false
        if (!existsInDatabase) return@withLock true // retainDraft writes the first complete snapshot.
        withContext(NonCancellable) {
            persist(updated)
            synchronized(this@ConversationSession) {
                val saved = lastWritten.savedColumns(updated)
                if (saved != lastWritten) confirmWrite(saved)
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
                    clearPermission()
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
            clearPermission()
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

    private val _execution = MutableStateFlow<RunningExecution?>(null)
    val execution = _execution.asStateFlow()
    private val slot = MainSlot(this, admission = {
        val pending = inbox.state.value
        Admission(existsInDatabase, committed.value.isAwaitingToolApproval, submittingMessage != null,
            pending.paused, pending.items.isNotEmpty(), activeReply?.settled == false || remotePermission.value != null ||
                subagents.state.value.values.any { it.durationMs == null })
    }, changed = { source ->
        if (source != null) _generationFailure.value = null
        _execution.value = source?.let {
            RunningExecution(Uuid.random(), if (it == Opening.MAINTENANCE) SessionActivity.Compressing else SessionActivity.Generating)
        }
    }, released = { cause ->
        onGenerationFinished(id, cause)
        if (refCount.get() <= 0) scheduleIdleCheck()
    })
    private val currentJob get() = slot.owner
    val isGenerating: Boolean get() = currentJob?.isActive == true
    val canStartNextTurn get() = slot.drain
    internal val idleForExclusiveWork get() = slot.idle
    internal fun start(source: Opening, claim: () -> Job?) = slot.start(source, claim)
    internal fun decide(source: Opening, launch: (suspend () -> Unit) -> Job, run: suspend () -> Unit) =
        slot.decision(source, launch, run)

    /** A notice is consumed only inside its owner. A queued personal input retains its own
     * receipt until the same transaction has removed it and appended its history origin. */
    internal fun startInbox(message: (QueuedMessage) -> Job, notices: () -> Job) = start(Opening.INBOX) {
        when (val next = inbox.takeNext()) {
            is InboxTurn.Message -> {
                submittingMessage = next.message
                try { message(next.message) } catch (error: Throwable) {
                    returnUncommitted(next.message)
                    throw error
                }
            }
            InboxTurn.Notices -> notices()
            null -> null
        }
    }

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

    /** Only stress tests may force an uncooperative predecessor. All normal work uses start/decide. */
    @androidx.annotation.VisibleForTesting
    internal fun setJob(job: Job?, cancelPrevious: Boolean = true, activity: SessionActivity = SessionActivity.Generating) =
        slot.replace(job, cancelPrevious, if (activity == SessionActivity.Compressing) Opening.MAINTENANCE else Opening.INBOX)

    fun getJob(): Job? = currentJob

    /** 占着任务槽的任务中途换了在做的事（生成回复的中途压缩上下文）；槽空着时不改 */
    @Synchronized
    fun setActivity(activity: SessionActivity) {
        _execution.value = execution.value?.copy(activity = activity)
    }

    fun cancelJobs(): List<Job> = slot.cancel()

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
        slot.invalidate()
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
