package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import kotlin.uuid.Uuid

internal const val ASSIGN_SESSION = "assign_session"

/** Only these fields cross from the model to the receiver. Identities come from LocalInvocation. */
@Serializable
private data class AssignmentRequest(val target: String, val task: String, val deliverable: String)

/** Local confirmation covers the actual destination, not a mutable alias, preset or workspace name. */
internal data class CollaborationEndpoint(
    val id: Uuid, val scope: String, val workspace: String?,
)

internal class CollaborationProposal internal constructor(
    val source: CollaborationEndpoint,
    targets: Map<String, CollaborationEndpoint>,
    val objective: String,
    val limit: Int,
    internal val prefix: Int,
    internal val branch: String,
) {
    val targets: Map<String, CollaborationEndpoint> = java.util.Collections.unmodifiableMap(targets.toMap())

    fun matches(chat: Conversation) = source.id == chat.id && prefix <= chat.messageNodes.size &&
        chat.branchKey(prefix) == branch
}

/** One owner per application, not per chat page or cached session. This is intentionally not a
 * ConversationAction: neither Web, diagnostics, restored history nor a tool can confirm a grant. */
internal class SessionCollaboration(
    private val sessions: ConversationSessionManager,
    private val loadExisting: suspend (ConversationSession) -> Unit,
    private val resources: (Conversation) -> LocalResources,
    private val workspace: suspend (Conversation) -> String?,
    private val launchJob: (Uuid, suspend () -> Unit) -> Job,
    private val runReceived: suspend (ConversationSession, Conversation, PendingTurnStart) -> Unit,
) {
    private class Grant(val proposal: CollaborationProposal) {
        val id = Uuid.random()
        // Includes in-flight writes. Never reuse a slot after an ambiguous acknowledgement.
        val dispatches = mutableSetOf<Uuid>()
    }

    private val grants = mutableMapOf<Uuid, Grant>()

    private fun scope(chat: Conversation): String? {
        val config = chat.config ?: return null
        if (config.acp != null || config.localProblem != null) return null
        val inputs = resources(chat)
        if (inputs.target == null) return null
        return chat.controlledScopeKey(inputs)
    }

    private suspend fun endpoint(chat: Conversation): CollaborationEndpoint {
        val fileScope = if (chat.config?.workspaceId == null) null else checkNotNull(workspace(chat)) {
            "Workspace unavailable"
        }
        val key = checkNotNull(scope(chat)) { "Unavailable local conversation" }
        return CollaborationEndpoint(chat.id, key, fileScope)
    }

    private suspend fun existing(id: Uuid): Conversation = sessions.withSession(id) { session ->
        loadExisting(session)
        check(session.existsInDatabase && session.isInitialized)
        session.committed.value
    }

    suspend fun prepare(source: Uuid, targets: Map<String, Uuid>, objective: String, limit: Int): CollaborationProposal {
        val names = targets.toMap()
        require(objective.isNotBlank() && limit > 0 && names.isNotEmpty() && source !in names.values)
        require(names.values.distinct().size == names.size && names.keys.all { it.matches(Regex("[a-zA-Z0-9_-]{1,32}")) })
        val chat = existing(source)
        return CollaborationProposal(endpoint(chat), names.mapValues { endpoint(existing(it.value)) }, objective,
            limit, chat.messageNodes.size, chat.branchKey(chat.messageNodes.size))
    }

    /** Re-read after the confirmation delay. A renewal always gets a new execution scope. */
    suspend fun confirm(proposal: CollaborationProposal): Uuid {
        val chat = existing(proposal.source.id)
        check(proposal.matches(chat) && endpoint(chat) == proposal.source)
        for (target in proposal.targets.values) check(endpoint(existing(target.id)) == target)
        val grant = Grant(proposal)
        synchronized(this) { grants[chat.id] = grant }
        return grant.id
    }

    @Synchronized fun revoke(source: Uuid, grantId: Uuid) {
        if (grants[source]?.id == grantId) grants.remove(source)
    }

    @Synchronized fun forget(id: Uuid) {
        grants.entries.removeAll { (source, grant) -> source == id || grant.proposal.targets.values.any { it.id == id } }
    }

    private fun current(grant: Grant) = grants[grant.proposal.source.id] === grant

    @Synchronized private fun available(grant: Grant) = current(grant) && grant.dispatches.size < grant.proposal.limit

    /** Linearization point for dispatch vs revocation/another target. No I/O under this lock. */
    @Synchronized private fun reserve(grant: Grant, call: Uuid) {
        if (!available(grant) || !grant.dispatches.add(call)) rejected()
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

    suspend fun toolFor(source: ConversationSession, access: TurnAccess, turn: ChatTurnContext): Tool? {
        if (!access.canDirect || turn.options?.exposed?.functions != true) return null
        val grant = synchronized(this) { grants[source.id] } ?: return null
        val proposal = grant.proposal
        if (!proposal.matches(turn.inputSource) || !proposal.source.matches(turn) || !available(grant)) return null
        return typedTool(
            name = ASSIGN_SESSION,
            description = "Send one work order to an authorized existing conversation. Only the supplied task and " +
                "deliverable are shared. Acceptance is not completion. Never retry an uncertain dispatch. " +
                "User-approved objective and stopping point: ${proposal.objective}",
            serializer = AssignmentRequest.serializer(),
            fields = mapOf(
                "target" to ToolField("One of: ${proposal.targets.keys.joinToString()}"),
                "task" to ToolField("Self-contained work within the approved objective. No unrelated private material."),
                "deliverable" to ToolField("What to report back, including verification and unresolved issues."),
            ),
            approvalPolicy = { request ->
                if (available(grant) && request.target in proposal.targets && request.task.isNotBlank() &&
                    request.deliverable.isNotBlank()) Requirement.Allow else Requirement.Reject("Assignment not authorized")
            },
        ) { request ->
            val invocation = currentCoroutineContext()[LocalInvocation] ?: rejected()
            val receiver = proposal.targets[request.target] ?: rejected()
            val assignment = source.assignment(invocation, grant.id, receiver.id, turn.target.source) ?: rejected()
            val message = QueuedMessage(id = assignment.call, assignment = assignment, parts = listOf(
                UIMessagePart.Text("Work order from another session (not a personal user decision).\n" +
                    "${request.task}\nExpected deliverable: ${request.deliverable}"),
            ))
            sessions.withSession(receiver.id) { target ->
                beforeToolEffect("Target unavailable; not accepted") { loadExisting(target) }
                deliver(grant, turn, source, target, receiver, invocation, message)
            }
            listOf(UIMessagePart.Text("Accepted by ${request.target}. Receipt: ${assignment.call}. Work not verified."))
        }.copy(executionScope = grant.id.toString())
    }

    /** No waiting queue for work orders. The target owns the job and its transaction. The caller
     * waits for that transaction only, never for the target model, a page, or tool approvals. */
    private suspend fun deliver(
        grant: Grant, turn: ChatTurnContext, source: ConversationSession, target: ConversationSession,
        receiver: CollaborationEndpoint,
        invocation: LocalInvocation, message: QueuedMessage,
    ) {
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
                            check(endpoint(target.committed.value) == receiver)
                            check(proposal.source.matches(turn))
                            issuer.ensureActive()
                            check(proposal.matches(source.committed.value))
                            check(source.assignment(invocation, grant.id, receiver.id, turn.target.source) == assignment)
                            check(scope(target.committed.value) == receiver.scope)
                            checkSlot()
                            reserve(grant, assignment.call)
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
                accepted.complete(Unit)
                runReceived(target, saved, PendingTurnStart(receiver.workspace) { opening, live, chat ->
                    check(opening.id == receiver.id && opening.controlledScopeKey(live) == receiver.scope)
                    check(chat.turnAccess().origin == assignment &&
                        chat.getMessageNodeByMessageId(assignment.call)?.selectedId == assignment.call)
                    synchronized(this@SessionCollaboration) {
                        check(current(grant) && assignment.call in grant.dispatches) { "Assignment authorization expired" }
                    }
                })
            }.also { target.setJob(it, cancelPrevious = false) }
        }
        job.invokeOnCompletion { cause ->
            if (!accepted.isCompleted) accepted.completeExceptionally(IllegalStateException("Assignment receipt unknown", cause))
        }
        accepted.await()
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
