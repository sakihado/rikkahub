package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.tool
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.model.ReviewReceipt
import me.rerere.rikkahub.data.ai.changeCandidate
import me.rerere.rikkahub.data.model.originalRows
import me.rerere.rikkahub.data.ai.LocalOptions
import me.rerere.rikkahub.data.ai.LocalResources
import me.rerere.rikkahub.data.ai.localProblem
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.core.ApprovalGate
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.AppRequestMeter
import me.rerere.rikkahub.data.ai.context.ContextAction
import me.rerere.rikkahub.data.ai.context.ContextStateException
import me.rerere.rikkahub.data.ai.context.RequestMeter
import me.rerere.rikkahub.data.ai.history.ConversationHistoryReader
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.approvalTarget
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.data.model.withToolApproval
import me.rerere.rikkahub.data.model.replyNode
import kotlin.uuid.Uuid

private val prettyDumpJson = Json {
    prettyPrint = true
    encodeDefaults = true
}

internal interface CrossSessionHost {
    val resourceChanges: Flow<Unit>
    val requestMeter: RequestMeter get() = AppRequestMeter
    fun resources(chat: Conversation): LocalResources
    fun picker(chat: Conversation): LocalOptions
    suspend fun options(chat: Conversation, switchable: Boolean, inputs: LocalOptions): ConversationOptions =
        chat.options(inputs, switchable, ToolEnvironment())

    fun getOrCreateSession(conversationId: Uuid): ConversationSession
    suspend fun <T> withSession(conversationId: Uuid, block: suspend (ConversationSession) -> T): T
    suspend fun <T> withLoadedSession(
        conversationId: Uuid,
        createIfMissing: Boolean = true,
        block: suspend (ConversationSession) -> T,
    ): T
    suspend fun ensureInitialized(session: ConversationSession)
    suspend fun getConversation(conversationId: Uuid): Conversation?

    fun createHistoryReader(conversationId: Uuid, messages: () -> List<UIMessage>): ConversationHistoryReader
    suspend fun writeWorkspaceDebugFile(workspaceId: String, fileName: String, content: String): String?

    fun launchObserverJob(observerId: Uuid, block: suspend () -> Unit): Job
    suspend fun continueObserverTurn(session: ConversationSession, claim: ReplyClaim)
    suspend fun emitObserverTurnDone(observerId: Uuid)
    suspend fun reportObserverApprovalFailure(session: ConversationSession, error: Exception)

    fun stopTargetJobs(target: ConversationSession): List<Job>
    fun submitTargetAction(id: Uuid, action: ConversationAction.Immediate, requestId: String)
    suspend fun performTargetAction(id: Uuid, action: ConversationAction, requestId: String): ActionResult
}

/**
 * Owns cross-conversation diagnostic authorization, proposals, continuous in-memory leases
 * (15/30/60 min, 30 actions, 6/min), target action dispatch, and manual single-shot `dump_request`
 * exports.
 *
 * Preserves the synchronous `Answered(CONSUMED)` write-ahead persistence barrier before target
 * dispatch and rejects non-local approvals without adding any crash-recovery log files.
 */
internal class CrossSessionCoordinator(
    scope: CoroutineScope,
    private val diagnostics: ChatDiagnostics,
    private val host: CrossSessionHost,
    private val monotonicClock: () -> Long = { SystemClock.elapsedRealtime() },
    watchLeases: Boolean = true,
) {
    val debugLeases: StateFlow<Map<Pair<Uuid, Uuid>, DebugLease>> = diagnostics.leases

    init {
        if (watchLeases) {
            // No permanent session references: loading a chat for observation must not pin its history.
            scope.launch(Dispatchers.Default) {
                debugLeases.collectLatest { active ->
                    if (active.isEmpty()) return@collectLatest
                    coroutineScope {
                        launch {
                            val until = active.values.minOf { it.deadline }
                            delay((until - monotonicClock()).coerceAtLeast(1L))
                            diagnostics.expireLeases()
                        }
                        host.resourceChanges.collect {
                            for (id in active.keys.map { it.second }.distinct()) {
                                val scopeKey = try {
                                    host.getConversation(id)?.let { it.debugScopeKey(host.resources(it)) }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    null
                                }
                                diagnostics.validateScope(id, scopeKey.orEmpty())
                            }
                        }
                    }
                }
            }
        }
    }

    suspend fun authorizeDiagnostics(observerId: Uuid, targetId: Uuid): String? {
        if (observerId == targetId) return null
        return host.withSession(targetId) { target ->
            host.ensureInitialized(target)
            if (!target.existsInDatabase) return@withSession null
            diagnostics.authorizeWithHistory(observerId, targetId, buildDiagnosticSnapshot(target))
        }
    }

    fun revokeDiagnostics(observerId: Uuid, targetId: Uuid) {
        diagnostics.revoke(observerId, targetId)
    }

    fun revokeConversation(conversationId: Uuid) {
        diagnostics.revokeConversation(conversationId)
    }

    fun isDiagnosticsAuthorized(observerId: Uuid, targetId: Uuid): Boolean =
        diagnostics.isAuthorized(observerId, targetId)

    fun diagnosticTargets(observerId: Uuid): List<DebugTargetSnapshot> =
        diagnostics.snapshotsFor(observerId)

    suspend fun prepareDebugGrant(observer: Uuid, target: Uuid): DebugGrantTarget? {
        if (!diagnostics.isAuthorized(observer, target)) return null
        return host.withLoadedSession(target, createIfMissing = false) { session ->
            val chat = session.committed.value
            refreshDiagnostics(session)
            val snapshot = diagnosticTargets(observer).firstOrNull { it.conversationId == target }
                ?: return@withLoadedSession null
            DebugGrantTarget(snapshot, chat.debugScopeKey(host.resources(chat)))
        }
    }

    suspend fun startContinuous(
        observer: Uuid,
        confirmed: DebugGrantTarget,
        options: DebugGrantOptions,
    ): Boolean {
        val latest = prepareDebugGrant(observer, confirmed.snapshot.conversationId) ?: return false
        if (confirmed.scopeKey != latest.scopeKey || confirmed.snapshot.shortId != latest.snapshot.shortId) return false
        return diagnostics.startContinuous(observer, confirmed, options)
    }

    fun stopContinuous(observer: Uuid, target: Uuid) = diagnostics.stopContinuous(observer, target)

    suspend fun readDebug(observer: Uuid, args: JsonObject): String = withContext(Dispatchers.Default) {
        val target = args.stringArg("target")
        val denied = """{"error":"unknown_target"}"""
        val id = diagnostics.snapshotFor(observer, target)?.conversationId ?: return@withContext denied
        host.withLoadedSession(id, createIfMissing = false) { session ->
            val chat = session.committed.value
            if (!session.existsInDatabase || chat.id != id) return@withLoadedSession denied
            val inputs = host.picker(chat)
            val execution = session.execution.value
            val view = debugReadView(
                args = args,
                chat = chat,
                inbox = session.inbox.state.value,
                inputs = inputs,
                queryOptions = { host.options(chat, session.canSwitchPreset, inputs) },
                request = diagnostics.shapeFor(observer, target),
                running = execution != null,
                execution = execution,
                dump = { requestId -> diagnostics.approvedDumpFor(observer, target, requestId) },
                meter = host.requestMeter,
                journal = diagnostics.contextJournal,
                samples = session.mainInputs,
            ) {
                host.createHistoryReader(id) { chat.messageNodes.flatMap { node -> node.candidates?.flatMap { it.originalRows() } ?: node.messages } }
            }
            refreshDiagnostics(session)
            // File reads may have suspended across a branch change, exclusion or data revocation.
            if (args.stringArg("view").equals("research", ignoreCase = true) &&
                (session.committed.value !== chat || !session.existsInDatabase ||
                    host.resources(chat).access != inputs.resources.access)) return@withLoadedSession denied
            // Archive reads may have suspended while the user revoked access.
            if (diagnostics.snapshotFor(observer, target)?.conversationId == id) view.toString() else denied
        }
    }

    fun buildDiagnosticSnapshot(session: ConversationSession, phase: String? = null): DebugTargetSnapshot {
        val conversation = session.committed.value
        val model = host.resources(conversation).target?.model
        val effectivePhase = phase ?: when {
            session.isGenerating -> "running"
            conversation.isAwaitingToolApproval -> "awaiting_approval"
            session.inbox.state.value.paused -> "paused"
            session.inbox.state.value.items.isNotEmpty() -> "queued"
            else -> "idle"
        }
        return DebugTargetSnapshot(
            conversationId = session.id,
            shortId = "",
            title = conversation.title,
            runtimeVersion = BuildConfig.VERSION_NAME,
            model = model?.displayName ?: "unknown",
            workspace = conversation.workspaceCwd,
            phase = effectivePhase,
            task = if (session.processingStatus.value != null) "processing" else null,
            queueSize = session.inbox.state.value.items.size + if (session.submittingMessage != null) 1 else 0,
            awaitingApproval = conversation.isAwaitingToolApproval,
            lastPersistedAt = session.lastFlushedAt,
        )
    }

    fun refreshDiagnostics(session: ConversationSession, phase: String? = null) {
        if (!diagnostics.isTracked(session.id)) return
        if (debugLeases.value.keys.any { it.second == session.id }) {
            val scope = runCatching { session.committed.value.let { it.debugScopeKey(host.resources(it)) } }.getOrNull()
            diagnostics.validateScope(session.id, scope.orEmpty())
        }
        diagnostics.updateSnapshot(buildDiagnosticSnapshot(session, phase))
    }

    fun handleCardShown(observerId: Uuid, toolCallId: String) {
        diagnostics.markShown(observerId, toolCallId)
    }

    fun turnApprovalHandler(observerId: Uuid, isDelegatedTurn: Boolean): TurnApprovalHandler =
        object : TurnApprovalHandler {
            override fun shouldIntercept(reason: AgentFinishReason, availableToolNames: Set<String>): Boolean =
                !isDelegatedTurn && reason is AgentFinishReason.AwaitingApproval &&
                    DEBUG_ACTION_TOOL_NAME in availableToolNames

            override suspend fun prepareReview(tool: UIMessagePart.Tool): UIMessagePart.Tool =
                if (tool.isNewDebugCard(0, 0)) review(observerId, tool) else tool

            override suspend fun tryAutoResolve(session: ConversationSession, tools: List<UIMessagePart.Tool>): Boolean {
                var resolved = false
                for (tool in tools) {
                    if (!tool.isPending || tool.toolName != DEBUG_ACTION_TOOL_NAME ||
                        tool.metadata?.get("debug_continuous")?.jsonPrimitive?.booleanOrNull != true ||
                        tool.metadata?.get("debug_single_only")?.jsonPrimitive?.booleanOrNull == true
                    ) continue
                    val proposal = diagnostics.proposal(observerId, tool.approvalId) ?: continue
                    if (proposal.leaseId == null || proposal.action.requiresManualSingleApproval) continue
                    val decision = DebugCardDecision(tool.approvalId, proposal.requestId, approved = true)
                    if (resolveDebugSend(session, decision, automatic = true)) resolved = true
                }
                return resolved
            }
        }

    private suspend fun review(observerId: Uuid, part: UIMessagePart.Tool): UIMessagePart.Tool {
        val args = part.inputAsJson() as? JsonObject
        val target = (args?.get("target") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val proposal = try {
            val selected = requireNotNull(diagnostics.snapshotFor(observerId, target))
            host.withLoadedSession(selected.conversationId, createIfMissing = false) { session ->
                val current = session.committed.value
                val inputs = host.picker(current)
                val parsed = parseDebugCommand(requireNotNull(args), current) { inputs.models[it]?.displayName }
                val reason = if ("reason" in args) args.stringArg("reason") else ""
                val scope = current.debugScopeKey(inputs.resources)
                val (inbox, job) = synchronized(session) { session.inbox.state.value to session.jobToken }
                val command = parsed.forQueue(inbox)
                val version = command.action.approvalVersion(current, inbox, job, inputs.resources.target, scope, command.preview)
                refreshDiagnostics(session)
                diagnostics.ensureProposal(
                    observerId, part.approvalId, target, command.preview, reason, version, command.action, scope,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val singleOnly = proposal?.action?.requiresManualSingleApproval == true
        val metadata = buildJsonObject {
            put("debug_request_id", proposal?.requestId ?: "")
            put("debug_target", target)
            put("debug_target_title", proposal?.targetSnapshot?.title ?: "unknown")
            put("debug_model", proposal?.targetSnapshot?.model ?: "unknown")
            put("debug_workspace", proposal?.targetSnapshot?.workspace ?: "none")
            put("debug_reason", proposal?.reason.orEmpty())
            put("debug_input", proposal?.preview.orEmpty())
            put("debug_continuous", !singleOnly && proposal?.leaseId != null)
            if (singleOnly) put("debug_single_only", true)
            if (proposal == null) put("debug_proposal_error", "invalid_or_expired")
        }
        return if (proposal == null) {
            part.copy(
                metadata = metadata,
                approvalState = ToolApprovalState.Denied("Invalid action, arguments, or target. Re-read debug_sessions/debug_read."),
            )
        } else {
            part.copy(metadata = metadata)
        }
    }

    /** Only the local card and a service-validated lease (when allowed by the action) may answer this tool. */
    suspend fun resolveDebugSend(
        session: ConversationSession,
        decision: DebugCardDecision,
        automatic: Boolean,
        onDecided: suspend (ReplyClaim) -> Unit = {},
    ): Boolean {
        val observerId = session.id
        val (callId, cardId, approved, options) = decision
        val source = if (automatic) ApprovalGate.Source.DIAGNOSTIC_LEASE else ApprovalGate.Source.DIAGNOSTIC_CARD
        val kind = if (approved) ToolApprovalState.Answered("") else ToolApprovalState.Denied()
        val initial = synchronized(session) {
            val chat = session.committed.value
            if (!automatic && chat.continuation(host.resources(chat).target?.source).blocksDecision) return false
            chat.approvalTarget(callId, kind, source) ?: return false
            session.claimReply()
        }
        val (_, pending) = initial.snapshot.approvalTarget(callId, kind, source) ?: return false
        fun decide(state: ToolApprovalState): ReplyClaim? = synchronized(session) {
            if (!initial.current(session)) return null
            session.tryUpdate { it.withToolApproval(callId, state, source) } ?: return null
            session.claimReply()
        }
        suspend fun finish(claim: ReplyClaim): Boolean {
            session.flush()
            if (!claim.current(session)) return false
            if (!claim.snapshot.isAwaitingToolApproval) onDecided(claim)
            return true
        }
        if (pending.toolName != DEBUG_ACTION_TOOL_NAME ||
            pending.metadata?.get("debug_request_id")?.jsonPrimitive?.contentOrNull != cardId
        ) return false
        val existingProposal = diagnostics.proposal(observerId, callId)
        if (existingProposal?.action?.requiresManualSingleApproval == true && (automatic || options != null)) {
            return false
        }
        val proposal = cardId?.takeIf { it.isNotEmpty() }?.let {
            diagnostics.consumeProposal(observerId, callId, approved, it, automatic)
        }
        proposal?.targetId?.let { id ->
            val kind = when {
                automatic -> "continuous_approved"
                approved -> "approved"
                else -> "denied"
            }
            diagnostics.record(id, "approval", kind, requestId = proposal.requestId)
        }
        if (!approved || proposal == null) {
            val reason = if (approved) "expired; create a new request" else "rejected"
            return finish(decide(ToolApprovalState.Denied("Debug request $cardId $reason")) ?: return false)
        }
        val id = proposal.requestId
        val consumed = debugAck(id, DebugRequestStatus.CONSUMED, "Approval consumed; dispatch result is pending")
        val claim = decide(ToolApprovalState.Answered(consumed))
        if (claim == null) {
            diagnostics.updateRequest(id, DebugRequestStatus.UNKNOWN)
            return false
        }
        // Synchronous write-ahead barrier: an interrupted observer must never replay an already dispatched input.
        try {
            session.flush()
        } catch (e: Exception) {
            diagnostics.updateRequest(id, DebugRequestStatus.UNKNOWN, error = e)
            throw e
        }
        if (!claim.current(session)) {
            diagnostics.updateRequest(id, DebugRequestStatus.STALE)
            return false
        }
        val effectiveOptions = options.takeUnless { proposal.action.requiresManualSingleApproval }
        val dispatch = try {
            dispatchDebugRequest(proposal, effectiveOptions, pending.inputAsJson().jsonObject) {
                session.baseVersion == claim.version && session.committed.value.replyNode?.currentMessage == claim.message &&
                    claim.message.id !in session.committed.value.contextState.excludedMessages
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnostics.updateRequest(id, DebugRequestStatus.UNKNOWN, error = e)
            DebugDispatchResult.Rejected(DebugRequestStatus.UNKNOWN, "Could not verify dispatch; do not retry automatically")
        }
        val (status, message) = when (dispatch) {
            DebugDispatchResult.Accepted -> DebugRequestStatus.ACCEPTED to
                "Accepted. Query debug_conversation with requestId and waitSeconds to check execution."

            is DebugDispatchResult.Rejected -> dispatch.status to dispatch.message
        }
        if (status != DebugRequestStatus.ACCEPTED) diagnostics.updateRequest(id, status)
        val answered = synchronized(session) {
            if (!claim.current(session)) return false
            session.tryUpdate { it.withDebugAnswer(callId, id, debugAck(id, status, message)) } ?: return false
            session.claimReply()
        }
        return finish(answered)
    }

    fun handleApproval(observerId: Uuid, decision: DebugCardDecision) {
        val session = host.getOrCreateSession(observerId)
        synchronized(session) {
            val previousJob = session.getJob()
            val version = session.baseVersion
            val job = host.launchObserverJob(observerId) {
                try {
                    afterPreviousGeneration(previousJob) {
                        host.ensureInitialized(session)
                        if (session.baseVersion != version) return@afterPreviousGeneration
                        val resolved = resolveDebugSend(session, decision, automatic = false) { claim ->
                            host.continueObserverTurn(session, claim)
                        }
                        if (!resolved) return@afterPreviousGeneration
                        host.emitObserverTurnDone(observerId)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    diagnostics.record(observerId, "error", "debug_approval", requestId = decision.requestId, error = e)
                    host.reportObserverApprovalFailure(session, e)
                }
            }
            session.setJob(job, cancelPrevious = false)
        }
    }

    private suspend fun dispatchDebugRequest(
        proposal: DebugActionProposal,
        options: DebugGrantOptions?,
        args: JsonObject,
        observerCurrent: () -> Boolean,
    ): DebugDispatchResult {
        val id = proposal.targetId ?: return DebugDispatchResult.Rejected(DebugRequestStatus.UNKNOWN, "Unknown target")
        val action = proposal.action
        val request = proposal.requestId
        return host.withLoadedSession(id, createIfMissing = false) { target ->
            val current = target.committed.value
            val inputs = host.picker(current)
            val (inbox, job) = synchronized(target) { target.inbox.state.value to target.jobToken }
            val scope = current.debugScopeKey(inputs.resources)
            diagnostics.validateScope(id, scope)
            // Re-resolve attachment references, configuration and the effective preview. No IO under either lock.
            val version = withContext(Dispatchers.Default) {
                runCatching {
                    val latest = parseDebugCommand(args, current) { inputs.models[it]?.displayName }.forQueue(inbox)
                    require(latest.action == action && latest.preview == proposal.preview)
                    action.approvalVersion(current, inbox, job, inputs.resources.target, scope, latest.preview)
                }.getOrNull()
            }
            var permitted = true
            var stoppedJobs = emptyList<Job>()
            val dispatch = synchronized(target) {
                val live = target.committed.value
                val streaming = when (action) {
                    is ConversationAction.Send -> job != null && target.jobToken == job
                    is ConversationAction.EditQueued, is ConversationAction.RemoveQueued,
                    ConversationAction.ResumeQueue, ConversationAction.Stop,
                    ConversationAction.DumpRequest -> true

                    else -> false
                }
                val fresh = host.resources(live)
                val configured = (action as? ConversationAction.Configure)?.modelId
                val unchanged = (live === current || streaming) && live.debugScopeKey(fresh) == scope &&
                    (action is ConversationAction.Send || action == ConversationAction.DumpRequest || target.inbox.state.value === inbox) &&
                    (action != ConversationAction.Stop && action !is ConversationAction.Send || target.jobToken == job) &&
                    (configured == null || host.picker(live).models[configured]?.displayName == inputs.models[configured]?.displayName)
                val needsModel = action.requiresModel ||
                    (action is ConversationAction.EditQueued && inbox.messages.firstOrNull { it.id == action.itemId }?.answer == true)
                dispatchApprovedDebugRequest(
                    proposal = proposal,
                    actualTargetId = live.id,
                    authorized = diagnostics.isAuthorized(proposal.observerId, id),
                    persisted = target.existsInDatabase,
                    modelAvailable = !needsModel || (fresh.target != null && live.config?.acp == null),
                    busy = action.blocked(live, target.getJob() != null, fresh.target?.source),
                    currentVersion = version.takeIf { unchanged && observerCurrent() },
                ) {
                    permitted = diagnostics.schedule(proposal, scope, options) {
                        diagnostics.updateRequest(request, DebugRequestStatus.ACCEPTED, request)
                        when (action) {
                            ConversationAction.Stop -> stoppedJobs = host.stopTargetJobs(target)
                            is ConversationAction.EditQueued -> checkNotNull(target.inbox.beginEdit(action.itemId))
                            is ConversationAction.RemoveQueued -> if (inbox.messages.any { it.id == action.itemId }) {
                                checkNotNull(target.inbox.beginEdit(action.itemId))
                            } else Unit
                            is ConversationAction.Immediate -> host.submitTargetAction(id, action, request)
                            else -> Unit
                        }
                    }
                }
            }
            if (!permitted) {
                return@withLoadedSession DebugDispatchResult.Rejected(
                    DebugRequestStatus.DENIED,
                    "Expired, revoked, changed or over limit; do not retry automatically.",
                )
            }
            if (dispatch == DebugDispatchResult.Accepted) {
                // No suspension between claiming the action and handing it to its normal business operation.
                // Never hold the diagnostics monitor during database writes, job joins or provider calls.
                try {
                    val result = when (action) {
                        ConversationAction.Stop -> {
                            stoppedJobs.forEach { it.join() }
                            ActionResult()
                        }

                        ConversationAction.DumpRequest -> ActionResult(
                            dump = exportCapturedRequest(
                                observerId = proposal.observerId,
                                targetId = id,
                                targetShortId = proposal.target,
                                requestId = request,
                            )
                        )

                        is ConversationAction.Immediate -> ActionResult()
                        else -> host.performTargetAction(id, action, request)
                    }
                    when (action) {
                        is ConversationAction.Send, is ConversationAction.Continue,
                        is ConversationAction.Regenerate, is ConversationAction.Compress -> Unit // Target job owns receipt.

                        is ConversationAction.Maintain -> {
                            // Paid plans own a compression job. Never acknowledge dispatch as completion.
                            val preview = checkNotNull(result.maintenance)
                            if (!preview.requiresModel) diagnostics.progress(request, "completed", DebugExecution.COMPLETED,
                                result = result.debugResult(), persisted = preview.canApply)
                        }

                        ConversationAction.DumpRequest -> {
                            val writtenToWorkspace =
                                result.dump?.get("delivered")?.jsonPrimitive?.contentOrNull == "workspace"
                            diagnostics.progress(
                                request,
                                "completed",
                                DebugExecution.COMPLETED,
                                result = result.debugResult(),
                                persisted = writtenToWorkspace,
                            )
                            diagnostics.record(id, "dump_request", "completed", requestId = request)
                        }

                        is ConversationAction.EditQueued, is ConversationAction.RemoveQueued -> {
                            val change = checkNotNull(result.queue)
                            diagnostics.progress(request, "completed", DebugExecution.COMPLETED, persisted = change.persisted)
                        }

                        else -> diagnostics.progress(
                            request,
                            "completed",
                            DebugExecution.COMPLETED,
                            result = result.debugResult(),
                            persisted = action != ConversationAction.ResumeQueue &&
                                action != ConversationAction.Stop && action !is ConversationAction.Fork &&
                                (action as? ConversationAction.Context)?.command?.action != ContextAction.PREVIEW,
                        )
                    }
                } catch (e: CancellationException) {
                    diagnostics.progress(request, "cancelled", DebugExecution.CANCELLED)
                    throw e
                } catch (e: Exception) {
                    diagnostics.progress(request, "action_failed", DebugExecution.FAILED, error = e)
                    diagnostics.record(id, "action", "failed", requestId = request, error = e)
                }
                refreshDiagnostics(target)
            }
            dispatch
        }
    }

    private suspend fun exportCapturedRequest(
        observerId: Uuid,
        targetId: Uuid,
        targetShortId: String,
        requestId: String,
    ): JsonObject = withContext(Dispatchers.IO) {
        val capture = diagnostics.latestCapture(observerId, targetShortId)
            ?: throw ContextStateException("NO_CAPTURED_REQUEST", "No captured request available for target")
        val payload = buildJsonObject {
            put("requestId", requestId)
            put("target", targetShortId)
            put("exportedAt", System.currentTimeMillis())
            put("captureSeq", capture.seq)
            put("capturedAt", capture.capturedAt)
            if (capture.turn == null) put("turn", JsonNull) else put("turn", capture.turn)
            put("projectedStep", capture.projectedStep ?: JsonNull)
            put("outboundHttp", capture.outboundHttp ?: JsonNull)
        }
        val formatted = prettyDumpJson.encodeToString(JsonObject.serializer(), payload)
        diagnostics.recordApprovedDump(observerId, targetId, requestId, formatted)

        val observerChat = host.getConversation(observerId)
        val workspaceId = observerChat?.takeIf { it.config?.let { config -> config.localProblem == null } == true }?.config?.workspaceId?.toString()
        val workspacePath = if (!workspaceId.isNullOrBlank()) {
            runCatching { host.writeWorkspaceDebugFile(workspaceId, "$requestId.json", formatted) }.getOrNull()
        } else {
            null
        }

        if (workspacePath != null) {
            buildJsonObject {
                put("delivered", "workspace")
                put("path", workspacePath)
                put("dumpId", requestId)
                put("totalChars", formatted.length)
            }
        } else {
            val preview = formatted.take(4000)
            buildJsonObject {
                put("delivered", "paginated")
                put("dumpId", requestId)
                put("totalChars", formatted.length)
                put("text", preview)
                put("truncated", formatted.length > preview.length)
                if (formatted.length > preview.length) put("nextOffset", preview.length)
            }
        }
    }
}

private fun debugAck(
    requestId: String?,
    status: DebugRequestStatus,
    message: String,
): String = buildJsonObject {
    put("requestId", requestId ?: "unknown")
    put("status", status.name.lowercase())
    put("message", message)
}.toString()

private fun Conversation.withDebugAnswer(toolCallId: String, requestId: String, answer: String): Conversation? {
    fun matches(tool: UIMessagePart.Tool): Boolean = tool.isLocallyOwned && tool.toolName == DEBUG_ACTION_TOOL_NAME &&
        tool.approvalId == toolCallId && tool.approvalState is ToolApprovalState.Answered &&
        tool.metadata?.get("debug_request_id")?.jsonPrimitive?.contentOrNull == requestId

    val node = replyNode ?: return null
    val candidate = node.selectedCandidate ?: return null
    val call = candidate.calls[Uuid.parse(toolCallId)] ?: return null
    if (!matches(call.tool(0))) return null
    val decision = call.decision ?: return null
    return changeCandidate(node.id) { it.append(ReviewReceipt(call.declaration.id, decision.id, answer)) }
}
