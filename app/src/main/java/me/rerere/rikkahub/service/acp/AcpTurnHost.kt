package me.rerere.rikkahub.service.acp

import me.rerere.rikkahub.service.asHistoryInput
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.HistoryCandidate
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.AcpConfig
import me.rerere.rikkahub.data.model.AcpSessionBinding
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.ConversationWriteReason
import me.rerere.rikkahub.service.PreparedTurn
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.service.TurnBackend
import me.rerere.rikkahub.service.TurnOutcome
import me.rerere.rikkahub.service.asUserMessage
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStdio
import me.rerere.workspace.WorkspaceType

internal class AcpTarget(val cwd: String, val fingerprint: String, val open: () -> WorkspaceStdio)

internal fun WorkspaceEntity?.supportsAcp(): Boolean = this != null &&
    type == WorkspaceType.LOCAL.name && shellStatus == WorkspaceShellStatus.READY.name

internal fun validAcpDirectory(directory: String?): Boolean {
    val root = WorkspaceManager.ROOTFS_WORKSPACE_DIR
    return directory == null || directory == root || directory.startsWith("$root/") && ".." !in directory.split('/')
}

internal suspend fun WorkspaceRepository?.acpTarget(chat: Conversation): AcpTarget {
    val id = chat.config?.workspaceId ?: throw AcpException(AcpFailure.WORKSPACE)
    val workspace = this?.getById(id.toString()) ?: throw AcpException(AcpFailure.WORKSPACE)
    val root = WorkspaceManager.ROOTFS_WORKSPACE_DIR
    val cwd = chat.workspaceCwd ?: root
    if (!workspace.supportsAcp() || chat.workspaceHostAccess ||
        !validAcpDirectory(cwd)
    ) throw AcpException(AcpFailure.WORKSPACE)
    val fingerprint = "${workspace.id}:${workspace.root}:${workspace.createdAt}:${workspace.shellCompatibilityMode}:$cwd"
    return AcpTarget(cwd, fingerprint) { openAgent(workspace, cwd) }
}

private fun reset(): Nothing = throw AcpException(AcpFailure.RESET)

/** Owns only the local lifecycle. The protocol adapter has no conversation, repository or tool table. */
internal class AcpTurnHost(private val resolve: suspend (Conversation) -> AcpTarget) {
    suspend fun send(
        session: ConversationSession,
        queued: QueuedMessage,
        run: suspend (PreparedTurn) -> TurnOutcome,
    ): TurnOutcome {
        var accepted = false
        try {
            if (queued.parts.isEmpty() || queued.parts.any { it !is UIMessagePart.Text }) throw AcpException(AcpFailure.TEXT)
            val incarnation = session.incarnation
            val selected = session.committed.value.config?.acp ?: reset()
            if (selected.needsReset) reset()
            val previous = selected.binding
            val input = if (session.usesOriginals) {
                MessageNode(candidates = listOf(HistoryCandidate.input(queued.asHistoryInput())))
            } else queued.asUserMessage().toMessageNode()
            // A brand-new chat must commit the actual first input, never a synthetic empty row.
            // Existing trees (especially loads) are not extended until setup succeeds.
            val firstSend = previous == null && session.committed.value.messageNodes.isEmpty()
            // Consume the binding durably *before* launching anything. A crash or Stop anywhere
            // below leaves no loadable remote ID. Never roll back a newer edit with the old snapshot.
            val source = session.update { latest ->
                val config = latest.config ?: reset()
                if (config.acp !== selected || session.incarnation != incarnation) reset()
                latest.copy(
                    config = config.copy(acp = selected.invalidated(), pendingFirstSend = false),
                    messageNodes = if (firstSend) latest.messageNodes + input else latest.messageNodes,
                )
            }
            accepted = firstSend
            var guard = source.config?.acp ?: reset()
            fun validate(chat: Conversation) {
                if (session.incarnation != incarnation || chat.config?.acp !== guard) reset()
            }
            session.flush(ConversationWriteReason.CHECKPOINT, ::validate)
            if (firstSend) session.submittingMessage = null
            val target = resolve(source)
            if (selected.backendId != AcpConfig.LOCAL) reset()
            if (previous != null) {
                val tail = source.messageNodes.lastOrNull()?.currentMessage ?: reset()
                if (previous.backendId != selected.backendId || previous.remoteSessionId.isBlank() ||
                    previous.workspaceFingerprint != target.fingerprint || previous.tailMessageId != tail.id ||
                    tail.role != MessageRole.ASSISTANT || tail.stopReason != AssistantStopReason.COMPLETED ||
                    tail.getTools().any { it.outcomeUnknown }
                ) reset()
            }
            suspend fun recheck() {
                currentCoroutineContext().ensureActive()
                if (resolve(source).fingerprint != target.fingerprint) reset()
                validate(session.committed.value)
            }
            validate(session.committed.value)
            return AcpSessionTransport.connect(target.open) { transport ->
                val connection = AcpConnection(transport)
                connection.initialize()
                recheck()
                val backend = connection.session(target.cwd, previous?.remoteSessionId)
                recheck()
                if (!firstSend) {
                    val added = session.update { latest ->
                        validate(latest)
                        latest.copy(messageNodes = latest.messageNodes + input)
                    }
                    accepted = true
                    guard = added.config?.acp ?: reset()
                    session.flush(ConversationWriteReason.CHECKPOINT, ::validate)
                    session.submittingMessage = null
                }
                val prepared = PreparedTurn(
                    backend = TurnBackend { history, sink ->
                        recheck()
                        if (history.lastOrNull()?.id != input.currentMessage.id) reset()
                        backend.run(history, sink)
                    },
                    senderName = "ACP",
                    onDurableStep = { recheck() },
                )
                val outcome = run(prepared)
                // TurnEngine has already acknowledged the exact terminal node. A missed save,
                // replacement, local mutation or ambiguous tool result leaves the binding invalid.
                if (outcome == TurnOutcome.Completed) {
                    recheck()
                    val rebound = session.update { latest ->
                        validate(latest)
                        val tail = latest.messageNodes.lastOrNull()?.currentMessage ?: reset()
                        if (tail.id != session.replyMessageId.value || tail.stopReason != AssistantStopReason.COMPLETED ||
                            tail.getTools().any { it.outcomeUnknown }
                        ) reset()
                        val binding = AcpSessionBinding(selected.backendId, backend.sessionId, target.fingerprint, tail.id)
                        latest.copy(config = checkNotNull(latest.config).copy(acp = selected.copy(binding = binding)))
                    }
                    try {
                        session.flush()
                    } catch (error: Exception) {
                        // Do not make an unacknowledged binding usable in memory on a failed save.
                        session.tryUpdate { current ->
                            val config = current.config ?: return@tryUpdate null
                            if (config.acp !== rebound.config?.acp || incarnation != session.incarnation) return@tryUpdate null
                            current.copy(config = config.copy(acp = selected.invalidated()))
                        }
                        throw error
                    }
                }
                outcome
            }
        } finally {
            if (!accepted && queued.reply == null && queued.debugRequestId == null) session.inbox.holdUnsent(queued)
        }
    }
}
