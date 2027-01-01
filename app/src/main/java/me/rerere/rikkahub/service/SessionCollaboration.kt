package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import me.rerere.ai.agent.LocalInvocation
import me.rerere.ai.core.ApprovalGate.Requirement
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolFailure
import me.rerere.ai.core.ToolField
import me.rerere.ai.core.beforeToolEffect
import me.rerere.ai.core.typedTool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.PendingTurnStart
import me.rerere.rikkahub.data.ai.LocalResources
import me.rerere.rikkahub.data.ai.branchKey
import me.rerere.rikkahub.data.ai.localProblem
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.replyNode
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import kotlin.uuid.Uuid

internal const val ASSIGN_SESSION = "assign_session"
internal const val WAIT_BACKGROUND = "wait_for_background"
internal const val END_COLLABORATION = "end_collaboration"

@Serializable
private data class WaitRequest(val task_id: String, val version: String)

@Serializable
private data class FinishRequest(val conclusion: String)

internal data class WorkStop(val receiver: Uuid, val opening: Uuid, val execution: Uuid)

/** Only these fields cross from the model to the receiver. Identities come from LocalInvocation. */
@Serializable
private data class AssignmentRequest(val target: String, val task: String, val deliverable: String)

internal class CollaborationProposal internal constructor(
    val source: CollaborationEndpoint,
    targets: Map<String, CollaborationEndpoint>,
    val objective: String,
    val limit: Int,
    val wakeLimit: Int,
    internal val prefix: Int,
    internal val branch: String,
    internal val previous: Uuid?,
) {
    val targets: Map<String, CollaborationEndpoint> = java.util.Collections.unmodifiableMap(targets.toMap())

    fun matches(chat: Conversation) = source.id == chat.id && prefix <= chat.messageNodes.size &&
        chat.branchKey(prefix) == branch
}

/** One decision for tools and optional post-turn requests. The grant may already be
 * closed by the time post-processing runs, even on an ordinary-looking director reply. */
internal class TurnExecutors(val tools: List<Tool>, private val controlled: Boolean, private val mainTarget: String) {
    fun metadataTarget(committed: Conversation): String? =
        mainTarget.takeIf { controlled || committed.requiresBoundMetadata() }
}

/** One owner per application, not per chat page or cached session. This is intentionally not a
 * ConversationAction: neither Web, diagnostics, restored history nor a tool can confirm a grant. */
internal class SessionCollaboration(
    private val sessions: ConversationSessionManager,
    private val loadExisting: suspend (ConversationSession) -> Unit,
    private val resources: (Conversation) -> LocalResources,
    private val workspace: suspend (Conversation) -> CollaborationWorkspace?,
    private val launchJob: (Uuid, suspend () -> Unit) -> Job,
    private val runReceived: suspend (ConversationSession, Conversation, PendingTurnStart) -> Unit,
) : CollaborationControls {
    private val grants = mutableMapOf<Uuid, CollaborationGrant>()
    private val revision = MutableStateFlow(0L)

    override fun observe(id: Uuid) = revision.map {
        synchronized(this) { grants.snapshot(id) }
    }.distinctUntilChanged()

    // Conflated invalidation; never holds sessions or drives execution.
    private fun publishChange() { revision.value++ }

    private fun scope(chat: Conversation, inputs: LocalResources = resources(chat)): String? {
        val config = chat.config ?: return null
        if (config.acp != null || config.localProblem != null) return null
        if (inputs.target == null) return null
        return chat.controlledScopeKey(inputs)
    }

    private suspend fun endpoint(chat: Conversation): CollaborationEndpoint {
        val fileScope = if (chat.config?.workspaceId == null) null else checkNotNull(workspace(chat)) {
            "Workspace unavailable"
        }
        val inputs = resources(chat)
        val key = checkNotNull(scope(chat, inputs)) { "Unavailable local conversation" }
        return chat.collaborationEndpoint(key, inputs, fileScope)
    }

    private suspend fun existing(id: Uuid): Conversation = sessions.withSession(id) { session ->
        loadExisting(session)
        check(session.existsInDatabase && session.isInitialized)
        session.committed.value
    }

    override suspend fun prepare(
        source: Uuid, targets: Map<String, Uuid>, objective: String, limit: Int, wakeLimit: Int,
    ): CollaborationProposal {
        val names = targets.toMap()
        require(objective.isNotBlank() && limit > 0 && wakeLimit > 0 && names.isNotEmpty() && source !in names.values)
        require(names.values.distinct().size == names.size && names.keys.all { it.matches(Regex("[a-zA-Z0-9_-]{1,32}")) })
        val previous = synchronized(this) { grants[source]?.id }
        val chat = existing(source)
        return CollaborationProposal(endpoint(chat), names.mapValues { endpoint(existing(it.value)) }, objective,
            limit, wakeLimit, chat.messageNodes.size, chat.branchKey(chat.messageNodes.size), previous)
    }

    /** Re-read after the confirmation delay. A renewal always gets a new execution scope. */
    override suspend fun confirm(proposal: CollaborationProposal): Uuid {
        val chat = existing(proposal.source.id)
        check(proposal.matches(chat) && endpoint(chat) == proposal.source)
        for (target in proposal.targets.values) check(endpoint(existing(target.id)) == target)
        val grant = CollaborationGrant(proposal)
        synchronized(this) {
            // Another visible page might have revoked/replaced this scope during confirmation.
            check(grants[chat.id]?.id == proposal.previous)
            grants[chat.id] = grant
            publishChange()
        }
        return grant.id
    }

    /** Capture the admitted slots atomically with disconnection. Never acquire a session
     * monitor under the grant monitor; check the slot before asking and again on consent. */
    private fun CollaborationGrant.stops(only: InputOrigin.Assignment? = null) = visits.values.mapNotNull {
        val order = it.order ?: return@mapNotNull null
        if ((only != null && order != only) || order.call in ended || it.terminal != null) null
        else it.workerSlot?.let { slot -> WorkStop(order.receiver, it.opening, slot) }
    }

    private fun WorkStop.running() = sessions.get(receiver)?.runningFor(opening) == execution

    @Synchronized private fun disconnect(source: Uuid, grantId: Uuid): CollaborationGrant? {
        val grant = grants[source]?.takeIf { it.id == grantId } ?: return null
        grants.remove(source)
        publishChange()
        return grant
    }

    override fun revoke(source: Uuid, grantId: Uuid): List<WorkStop> = synchronized(this) {
        disconnect(source, grantId)?.stops().orEmpty()
    }.filter { it.running() }

    @Synchronized fun clear() { grants.clear(); publishChange() }

    @Synchronized fun forget(id: Uuid) {
        grants.remove(id)
        for (grant in grants.values) {
            if (grant.proposal.targets.values.none { it.id == id }) continue
            grant.unavailable.add(id)
            for (visit in grant.visits.values) {
                if (visit.order?.receiver == id) grant.end(visit.order.call)
            }
        }
        publishChange()
    }

    private fun authorized(grant: CollaborationGrant) = grants[grant.proposal.source.id] === grant
    private fun current(grant: CollaborationGrant) = authorized(grant) && grant.scheduling

    private fun current(visit: CollaborationVisit) = current(visit.grant) &&
        visit.order?.call !in visit.grant.ended

    override fun end(order: InputOrigin.Assignment): List<WorkStop> = synchronized(this) {
        val grant = grants[order.sender] ?: return emptyList()
        if (grant.id != order.grantId || grant.visits[order.receiver to order.call]?.order != order) return emptyList()
        val targets = grant.stops(order)
        grant.end(order.call)
        publishChange()
        targets
    }.filter { it.running() }

    @Synchronized fun issues(source: Uuid): Map<Uuid, String> = grants[source]?.issues?.toMap().orEmpty()

    @Synchronized private fun invalidate(visit: CollaborationVisit, reason: String) {
        val grant = visit.grant
        if (!current(visit)) return
        grant.issues[visit.order?.call ?: visit.opening] = reason
        if (visit.order != null) grant.end(visit.order.call) else {
            // Don't turn a failure to store A's receipt into a revocation of work already
            // committed at B. Stop *new* scheduling; actual revoke/stop still fences B.
            grant.scheduling = false
            grant.pending.clear()
        }
        publishChange()
    }

    fun stopTarget(order: InputOrigin.Assignment): WorkStop? = synchronized(this) {
        grants[order.sender]?.takeIf(::current)?.stops(order)?.singleOrNull()
    }?.takeIf { it.running() }

    override suspend fun stopConfirmed(target: WorkStop): Boolean {
        val job = sessions.get(target.receiver)?.stopWork(target.opening, target.execution) ?: return false
        job.join()
        return true
    }

    /** Called synchronously before publication. Sampling StateFlow later misses away-and-back
     * changes. Metadata, ordinary answer appends and automatic context maintenance don't detach. */
    @Synchronized fun historyChanged(before: Conversation, next: Conversation?) {
        if (grants.isEmpty()) return
        val id = before.id
        if (id !in grants && grants.values.none { grant -> grant.visits.keys.any { it.first == id } }) return
        val old = before.messageNodes
        val nodes = next?.messageNodes
        val changed = next == null || nodes == null || old.size > nodes.size ||
            !before.contextState.excludedMessages.containsAll(next.contextState.excludedMessages) ||
            old.indices.any { i ->
                val a = old[i]
                val b = nodes[i]
                a !== b && (a.id != b.id || a.selectedId != b.selectedId ||
                    a.selectedCandidate?.pending != b.selectedCandidate?.pending &&
                    b.selectedCandidate?.pending?.any { !it.returned } == true)
            }
        val added = if (nodes == null || old.size >= nodes.size) emptyList() else
            nodes.subList(old.size, nodes.size).mapNotNull { it.selectedCandidate?.inputOrigin }
        val takeover = added.any { it == InputOrigin.User || it is InputOrigin.Delegated }
        val assigned = added.any { it is InputOrigin.Assignment }
        if (next != null && before.isAwaitingToolApproval != next.isAwaitingToolApproval) {
            val opening = next.turnAccess().opening
            for (grant in grants.values) {
                val visit = grant.visits[id to opening] ?: continue
                visit.awaitingApproval = next.isAwaitingToolApproval
                publishChange()
            }
        }
        if (!changed && !takeover && !assigned) return
        val source = grants[id]
        if (source != null && (changed || assigned || source.visits.isNotEmpty())) grants.remove(id)
        if (changed || takeover) for (grant in grants.values) {
            for (visit in grant.visits.values) {
                val order = visit.order ?: continue
                if (order.receiver == id) grant.end(order.call)
            }
        }
        publishChange()
    }

    @Synchronized fun directorGrant(id: Uuid): Uuid? = grants[id]?.takeIf(::current)?.id

    @Synchronized private fun available(grant: CollaborationGrant) = current(grant) &&
        grant.dispatches.size < grant.proposal.limit && grant.wakes.size < grant.proposal.wakeLimit

    @Synchronized private fun availableTargets(grant: CollaborationGrant) = grant.proposal.targets.filterValues {
        it.id !in grant.unavailable
    }

    /** Linearization point for dispatch vs revocation/another target. No I/O under this lock. */
    @Synchronized private fun reserve(grant: CollaborationGrant, receiver: CollaborationEndpoint, order: InputOrigin.Assignment) {
        if (!available(grant) || receiver.id in grant.unavailable || grants.values.any { it.occupied(receiver.id) } ||
            !grant.dispatches.add(order.call)) rejected()
        grant.visit(receiver, order.call, order)
        publishChange()
    }

    /** Bind the approved endpoint to the producer of this tool call, not the composer for
     * the next turn. Only history/slot ownership and revocable resources are live. */
    private suspend fun CollaborationEndpoint.matches(turn: ChatTurnContext): Boolean {
        val opening = turn.inputSource
        if (id != turn.conversationId || scope != opening.controlledScopeKey(turn.scope.resources)) return false
        if (turn.scope.choices.workspaceId != null) {
            val environment = turn.options?.environment ?: return false
            if (workspace == null || !environment.workspaceReady || environment.workspaceKey != workspace ||
                !turn.workspaceCurrent()) return false
        }
        // Re-resolve the originally approved resources (including the delegate route and
        // service permissions) without adopting a newly selected model or search mode.
        return turn.bindingIsCurrent() && scope(opening) == scope
    }

    /** Add only collaboration tools here: an authorized result may direct the next work order,
     * but does not inherit personal-only diagnostics, approval interception or subagents. */
    suspend fun executors(session: ConversationSession, access: TurnAccess, turn: ChatTurnContext): TurnExecutors {
        val base = turn.executorsForTurn(!access.canDirect)
        fun bind(tools: List<Tool>, controlled: Boolean): TurnExecutors {
            turn.options?.resolution?.checkExecutors(tools)
            return TurnExecutors(tools, controlled, turn.target.requestKey)
        }
        if (access.searchOnly) return bind(emptyList(), false)
        val opening = access.opening ?: return bind(base, false)
        val visit = synchronized(this) {
            if (access.diagnostic || access.regenerated) null else {
                val bound = grants.values.firstNotNullOfOrNull { it.visits[session.id to opening] }
                if (bound != null) bound.takeIf { current(it) && it.terminal == null }
                // Resumes (including approval and denial) may use an existing visit only.
                else grants[session.id]?.takeIf {
                    it.id == access.newDirectorGrant && current(it) && it.proposal.matches(turn.inputSource)
                }?.let { it.visit(it.proposal.source, opening) }
            }
        }?.takeIf {
            val matches = it.endpoint.matches(turn)
            if (!matches) invalidate(it, "Execution destination changed; confirm a new scope")
            matches
        }
        if (visit?.order != null) {
            // Only a live receiver or its admitted continuation binds the actual slot. Never
            // infer execution ownership from a selected historical input when a stop arrives.
            val slot = session.executionIdFor(checkNotNull(currentCoroutineContext()[Job]))
            synchronized(this) { visit.workerSlot = slot; publishChange() }
        }
        val controlled = visit != null || access.origin is InputOrigin.Assignment || access.origin is InputOrigin.Report
        if (!controlled || turn.options?.exposed?.functions != true) return bind(base, controlled)
        val tools = base.map { tool ->
            if (tool.name != "workspace_shell") tool else tool.copy(
                description = if (visit?.order == null) tool.description else tool.description +
                    " For this assignment only: register required background results with $WAIT_BACKGROUND before yielding. " +
                    "Unregistered commands do not wake you.",
                execute = { args ->
                    val route = CollaborationShell { invocation, id -> visit?.let { register(it, invocation, id) } }
                    withContext(route) { tool.execute(args) }
                },
            )
        }.toMutableList()
        if (visit == null) return bind(tools, controlled)
        fun add(tool: Tool) {
            if (tools.none { it.name == tool.name }) tools.add(tool)
        }
        val grant = visit.grant
        if (visit.order != null) {
            if (tools.any { it.name == "workspace_shell" }) add(waitTool(session, visit, turn))
        } else {
            if (available(grant) && availableTargets(grant).isNotEmpty()) add(assignmentTool(session, visit, turn))
            add(typedTool(
                END_COLLABORATION, "End this collaboration when acceptance or the agreed stopping point is reached. " +
                    "No further assignments or automatic results; does not kill running jobs. " +
                    "Approved objective: ${grant.proposal.objective}. " +
                    if (available(grant)) "" else "Action limit reached. Identify unresolved work; do not promise automatic follow-up.",
                FinishRequest.serializer(), mapOf("conclusion" to ToolField("What was verified or remains unresolved.")),
            ) {
                val invocation = currentCoroutineContext()[LocalInvocation] ?: rejected()
                session.controlledCall(invocation, grant.id, opening, END_COLLABORATION, turn.target.source) ?: rejected()
                disconnect(session.id, grant.id)
                listOf(UIMessagePart.Text("Collaboration closed. Independent work was not stopped."))
            }.copy(executionScope = grant.id.toString()))
        }
        return bind(tools.sortedBy { it.name }, controlled)
    }

    private fun waitTool(session: ConversationSession, visit: CollaborationVisit, turn: ChatTurnContext) = typedTool(
        WAIT_BACKGROUND, "Before ending this reply, register each REQUIRED result of a background shell task " +
            "started in this reply. Then give progress only and yield; do not poll. Optional services/downloads " +
            "do not delay delivery. Without a wait, only your final visible answer is returned to the sender.",
        WaitRequest.serializer(), mapOf(
            "task_id" to ToolField("Exact task id from this reply's workspace_shell."),
            "version" to ToolField("Exact commit / run id or other immutable result reference to check."),
        ),
    ) { request ->
        val invocation = currentCoroutineContext()[LocalInvocation] ?: rejected()
        session.controlledCall(invocation, visit.grant.id, visit.opening, WAIT_BACKGROUND, turn.target.source) ?: rejected()
        val reply = session.revisions.value.conversation.replyNode?.selectedCandidate
        val message = synchronized(this) {
            if (!current(visit) || visit.terminal != null) rejected()
            val task = visit.tasks[request.task_id]
            val call = task?.let { reply?.calls?.get(it.call) }
            when {
                task == null || task.lost || task.reply != invocation.replyId || call?.declaration?.name != "workspace_shell" ||
                    call.result?.outcome != LocalResult.Outcome.SUCCESS || request.version.isBlank() ||
                    task.version != null && task.version != request.version -> {
                    visit.missing = "${request.task_id.take(64)} (${request.version.take(128)})"
                    "Cannot verify this dependency. Report it as unresolved; no automatic wait."
                }
                task.readCall != null -> "Already read in this reply. Use that result; no further wake."
                else -> {
                    task.version = request.version
                    "Registered ${task.task} (${task.version}). End this turn with progress only; do not poll."
                }
            }
        }
        listOf(UIMessagePart.Text(message))
    }.copy(executionScope = visit.grant.id.toString())

    @Synchronized private fun register(visit: CollaborationVisit, invocation: LocalInvocation, id: String): ShellReceipt? {
        if (!current(visit) || visit.terminal != null || id in visit.tasks) return null
        visit.tasks[id] = ShellDependency(id, invocation.replyId, invocation.callId)
        // Handles can outlive their grant. Only retain coordinates in the shell manager.
        return receipt(visit.grant.proposal.source.id, visit.grant.id, visit.endpoint.id to visit.opening, id)
    }

    private fun receipt(source: Uuid, grantId: Uuid, key: Pair<Uuid, Uuid>, id: String): ShellReceipt =
        object : ShellReceipt {
            override fun exited(notice: UIMessagePart.Notice?) = update { task ->
                if (task.notice == null && !task.scheduled && !task.withdrawn) {
                    if (notice == null) withdraw(task, null) else task.notice = notice
                }
            }

            override suspend fun consumed() {
                val reader = currentCoroutineContext()[LocalInvocation]
                update { withdraw(it, reader) }
            }

            override fun lost() = update { withdraw(it, null) }

            private fun update(change: CollaborationVisit.(ShellDependency) -> Unit) {
                val wake = synchronized(this@SessionCollaboration) {
                    val grant = grants[source]?.takeIf { it.id == grantId } ?: return
                    val visit = grant.visits[key]?.takeIf(::current) ?: return
                    visit.change(visit.tasks[id] ?: return)
                    visit.schedule().also { publishChange() }
                }
                if (wake != null) notifyDestination(wake)
            }
        }

    /** The engine supplies a settled opening only after the terminal write. Never use a job
     * completion, UI event, or the shell exit code as evidence of a completed answer. */
    fun settled(session: ConversationSession, opening: Uuid, outcome: TurnOutcome) {
        val visit = synchronized(this) {
            grants.values.firstNotNullOfOrNull { it.visits[session.id to opening] }
        } ?: return
        val saved = session.revisions.value.conversation
        val result = saved.terminalSource(opening, outcome) ?: run {
            if (outcome is TurnOutcome.Failed) invalidate(visit, "Terminal write not confirmed; inspect the worker")
            return
        }
        if (!session.committed.value.includes(result)) return
        val wake = synchronized(this) {
            if (!current(visit) || visit.terminal != null) return
            // A failed director must not silently resume after its empty paused inbox is
            // evicted, even if a sibling's assignment was already acknowledged.
            if (visit.order == null && result.reason != me.rerere.ai.ui.AssistantStopReason.COMPLETED) {
                invalidate(visit, "Director did not finish; inspect pending work")
                return
            }
            visit.settle(result, saved.replyNode?.selectedCandidate)
            visit.schedule().also { publishChange() }
        }
        if (wake != null) notifyDestination(wake)
    }

    private fun notifyDestination(wake: CollaborationWake) {
        synchronized(this) {
            if (!current(wake.visit) || wake.id !in wake.visit.grant.pending) return
        }
        // A may be off screen or already evicted. A later slot release/resume also drains
        // the same queue. Never acquire two session monitors or hold a grant across IO.
        sessions.launchWithSession(wake.destination.id) { session ->
            try {
                loadExisting(session)
                dispatch(session)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                synchronized(this@SessionCollaboration) {
                    if (wake.id in wake.visit.grant.pending) failed(wake, "Conversation unavailable; verify manually")
                }
            }
        }
    }

    @Synchronized private fun failed(wake: CollaborationWake, reason: String) {
        val grant = wake.visit.grant
        grant.pending.remove(wake.id)
        grant.issues.putIfAbsent(wake.order?.call ?: wake.id, reason)
        wake.order?.let { grant.end(it.call) }
        publishChange()
    }

    /** Last lane in dispatchInbox. Leaving a busy/paused lane untouched is important: a job
     * completion will eventually re-enter here, not consume this result with the next step. */
    fun dispatch(session: ConversationSession): Job? = synchronized(session) {
        if (!session.existsInDatabase || !session.idleForExclusiveWork || !session.inbox.acceptsDirect()) return null
        val wake = synchronized(this) {
            val item = grants.values.firstNotNullOfOrNull { grant ->
                grant.pending.values.firstOrNull { it.destination.id == session.id }
            } ?: return null
            item.visit.grant.pending.remove(item.id)
            item
        }
        session.resetReplyId()
        launchJob(session.id) {
            try {
                receive(session, wake)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // No retry after a missing SQL acknowledgement, even if the append can't be
                // found in memory. The originals, not this diagnostic, establish receipt.
                failed(wake, "Delivery or execution not confirmed; check both conversations")
            }
        }.also { session.setJob(it, cancelPrevious = false) }
    }

    private suspend fun receive(session: ConversationSession, wake: CollaborationWake) {
        val owner = checkNotNull(currentCoroutineContext()[Job])
        val producer = wake.visit
        val grant = producer.grant
        val destination = wake.destination
        val source = grant.proposal.source
        val order = wake.order
        // Resolve from the producer's latest committed branch. Keep no private report text
        // in a notification queue. A live edit/stop also invalidates the claim during SQL.
        val origin = existing(producer.endpoint.id)
        check(origin.includes(wake.result))
        if (!wake.report && order != null) {
            val sender = existing(source.id)
            check(grant.proposal.matches(sender) && endpoint(sender).sameDestination(source))
        }
        val input = if (wake.report) {
            origin.report(checkNotNull(order), wake.result, wake.id, producer.missing)
        } else {
            val answer = origin.messageNodes.single { it.selectedId == wake.result.reply }.selectedCandidate!!
            check(wake.tasks.all { task ->
                task.reply == answer.id && answer.calls[task.call]?.result?.outcome == LocalResult.Outcome.SUCCESS
            })
            synchronized(this) { wake.notice() }
        }
        val message = QueuedMessage(id = input.id, parts = input.parts, delivery = input)
        fun eligible(chat: Conversation) {
            check(chat.id == destination.id && !chat.isAwaitingToolApproval && session.existsInDatabase)
            if (destination == source) {
                check(grant.proposal.matches(chat))
                if (order != null) check(chat.accepted(order))
            }
            if (!wake.report) check(chat.includes(wake.result))
        }
        val saved = session.acceptInput(message, checkpoint = true, beforeCommit = {
            check(endpoint(session.committed.value).sameDestination(destination))
            check(scope(session.committed.value) == destination.scope)
            eligible(session.committed.value)
            owner.ensureActive()
            check(session.getJob() === owner && session.inbox.acceptsDirect())
            synchronized(this) {
                check(current(producer) && wake.tasks.none { it.withdrawn })
                if (grant.wakes.size >= grant.proposal.wakeLimit) {
                    failed(wake, "Automatic wake limit reached; verification pending")
                    throw ToolFailure("Wake limit reached")
                }
                check(grant.wakes.add(wake.id))
                publishChange()
            }
        }) { chat ->
            eligible(chat)
            check(chat.getMessageNodeByMessageId(wake.id) == null)
            if (wake.report) check(chat.messageNodes.none { node ->
                node.candidates.orEmpty().any { (it.inputOrigin as? InputOrigin.Report)?.assignment == order }
            })
            chat.appendOpening(message)
        }
        synchronized(this) {
            if (!current(producer)) return // Accepted in SQL; no permission to open a turn.
            wake.tasks.forEach { it.notice = null }
            grant.visit(destination, input.id, order.takeUnless { wake.report }).receipt = WorkPhase.ACCEPTED
            if (wake.report) producer.reportReceived = true
            publishChange()
        }
        runReceived(session, saved, PendingTurnStart(destination.workspace) { opening, live, chat ->
            // Before first dispatch the *delivery* still owns admission. Withdrawing it is
            // cancellation of this opening, not failure of a running director. Detach the
            // provisional visit before TurnEngine publishes a durable cancellation.
            synchronized(this@SessionCollaboration) {
                if (!current(producer)) {
                    grant.visits.remove(destination.id to input.id)
                    throw CancellationException("Collaboration delivery withdrawn before dispatch")
                }
                check(wake.id in grant.wakes && wake.tasks.none { it.withdrawn })
            }
            check(opening.controlledScopeKey(live) == destination.scope && chat.id == destination.id)
            check(session.inbox.state.value.let { it.messages.isEmpty() && !it.paused })
            check(chat.turnAccess().opening == input.id && input.id !in chat.contextState.excludedMessages)
        })
    }

    private fun assignmentTool(source: ConversationSession, visit: CollaborationVisit, turn: ChatTurnContext): Tool {
        val grant = visit.grant
        val proposal = grant.proposal
        return typedTool(
            name = ASSIGN_SESSION,
            description = "Send one work order to an authorized existing conversation. Only the supplied task and " +
                "deliverable are shared. Acceptance is not completion. Never retry an uncertain dispatch. " +
                "User-approved objective and stopping point: ${proposal.objective}",
            serializer = AssignmentRequest.serializer(),
            fields = mapOf(
                "target" to ToolField("One of: ${availableTargets(grant).keys.joinToString()}"),
                "task" to ToolField("Self-contained work within the approved objective. No unrelated private material."),
                "deliverable" to ToolField("What to report back, including verification and unresolved issues."),
            ),
            approvalPolicy = { request ->
                if (available(grant) && request.target in availableTargets(grant) && request.task.isNotBlank() &&
                    request.deliverable.isNotBlank()) Requirement.Allow else Requirement.Reject("Assignment not authorized")
            },
        ) { request ->
            val invocation = currentCoroutineContext()[LocalInvocation] ?: rejected()
            val receiver = proposal.targets[request.target] ?: rejected()
            val site = source.controlledCall(invocation, grant.id, visit.opening, ASSIGN_SESSION, turn.target.source) ?: rejected()
            val assignment = InputOrigin.Assignment(grant.id, source.id, site.replyId, site.run.id,
                site.run.branchKey, invocation.callId, receiver.id)
            val message = QueuedMessage(id = assignment.call, assignment = assignment, parts = listOf(
                UIMessagePart.Text("Work order from another session (not a personal user decision).\n" +
                    "${request.task}\nExpected deliverable: ${request.deliverable}"),
            ))
            sessions.withSession(receiver.id) { target ->
                beforeToolEffect("Target unavailable; not accepted") { loadExisting(target) }
                deliver(visit, turn, source, target, receiver, invocation, message)
            }
            val remaining = synchronized(this) { if (available(grant)) proposal.limit - grant.dispatches.size else 0 }
            listOf(UIMessagePart.Text("Accepted by ${request.target}. Receipt: ${assignment.call}. Work not verified. " +
                "Up to $remaining further assignments. Yield if waiting for reports; do not poll."))
        }.copy(executionScope = grant.id.toString())
    }

    /** No waiting queue for work orders. The target owns the job and its transaction. The caller
     * waits for that transaction only, never for the target model, a page, or tool approvals. */
    private suspend fun deliver(
        visit: CollaborationVisit, turn: ChatTurnContext, source: ConversationSession, target: ConversationSession,
        receiver: CollaborationEndpoint,
        invocation: LocalInvocation, message: QueuedMessage,
    ) {
        val grant = visit.grant
        val assignment = checkNotNull(message.assignment)
        val proposal = grant.proposal
        val accepted = CompletableDeferred<Unit>()
        val issuer = currentCoroutineContext()
        val job = synchronized(target) {
            if (!target.existsInDatabase || !target.idleForExclusiveWork || !target.inbox.acceptsDirect()) rejected()
            target.resetReplyId()
            launchJob(target.id) {
                val saved = try {
                    target.commitAssignment(message) { checkSlot ->
                        beforeToolEffect("Authorization or destination changed; not accepted") {
                            check(endpoint(target.committed.value).sameDestination(receiver))
                            check(proposal.source.matches(turn))
                            issuer.ensureActive()
                            check(proposal.matches(source.committed.value))
                            check(source.controlledCall(invocation, grant.id, visit.opening, ASSIGN_SESSION,
                                turn.target.source)?.run?.id == assignment.execution)
                            check(scope(target.committed.value) == receiver.scope)
                            checkSlot()
                            reserve(grant, receiver, assignment)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Only a known refusal may produce a negative tool result. A missing SQL
                    // acknowledgement leaves the source dispatch unknown, not safe to resend.
                    accepted.completeExceptionally(e)
                    return@launchJob
                }
                synchronized(this@SessionCollaboration) {
                    grant.visits[receiver.id to assignment.call]?.receipt = WorkPhase.ACCEPTED
                    publishChange()
                }
                accepted.complete(Unit)
                runReceived(target, saved, PendingTurnStart(receiver.workspace) { opening, live, chat ->
                    check(opening.id == receiver.id && opening.controlledScopeKey(live) == receiver.scope)
                    check(target.inbox.state.value.let { it.messages.isEmpty() && !it.paused })
                    check(chat.turnAccess().origin == assignment &&
                        chat.getMessageNodeByMessageId(assignment.call)?.selectedId == assignment.call)
                    synchronized(this@SessionCollaboration) {
                        check(authorized(grant) && assignment.call in grant.dispatches && assignment.call !in grant.ended) { "Assignment authorization expired" }
                    }
                })
            }.also { target.setJob(it, cancelPrevious = false) }
        }
        job.invokeOnCompletion { cause ->
            if (!accepted.isCompleted) accepted.completeExceptionally(IllegalStateException("Assignment receipt unknown", cause))
        }
        try {
            accepted.await()
        } catch (error: Exception) {
            // A reservation alone cannot tell the UI that the receiver committed. Don't
            // release the reservation or turn uncertainty into permission to retry.
            synchronized(this) {
                val worker = grant.visits[receiver.id to assignment.call]
                if (worker != null && worker.receipt == WorkPhase.SUBMITTING) {
                    worker.receipt = WorkPhase.UNCONFIRMED
                    publishChange()
                }
            }
            throw error
        }
    }
}

private fun rejected(): Nothing = throw ToolFailure("Assignment unavailable or busy; not accepted")

/** The receiver owns deduplication. The opening and the receipt identity are one original;
 * neither a previously consumed allowance nor an in-memory job is proof of delivery. */
internal suspend fun ConversationSession.commitAssignment(
    message: QueuedMessage, authorize: suspend (checkSlot: () -> Unit) -> Unit,
): Conversation {
    val owner = checkNotNull(currentCoroutineContext()[Job])
    fun requireSlot() {
        owner.ensureActive()
        if (message.assignment?.receiver != id || !existsInDatabase || getJob() !== owner || !inbox.acceptsDirect()) rejected()
    }
    return acceptInput(message, checkpoint = true, beforeCommit = {
        authorize(::requireSlot)
    }) { chat ->
        requireSlot()
        if (chat.isAwaitingToolApproval || chat.getMessageNodeByMessageId(message.id) != null) rejected()
        chat.appendOpening(message)
    }
}
