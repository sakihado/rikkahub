package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import me.rerere.rikkahub.data.ai.subagent.SourceLine
import me.rerere.rikkahub.data.ai.subagent.SourceSelection
import me.rerere.rikkahub.data.ai.subagent.SubagentTask
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationSummary
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.service.acp.AcpPermission
import kotlin.uuid.Uuid

/** Device-only operations. These are not part of the facade given to Web, tools or observers. */
internal interface ChatControls : ConversationFacade {
    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
    )

    fun dismissError(id: Uuid)
    fun clearAllErrors()

    suspend fun historyEstimate(id: Uuid): me.rerere.ai.util.RequestSizeEstimate
    fun canAttachDraft(id: Uuid): Boolean
    fun retainDraft(id: Uuid)
    suspend fun toggleNodeFavorite(conversationId: Uuid, nodeId: Uuid)
    fun getLiveSupplementStepFlow(conversationId: Uuid): StateFlow<LiveSupplementStep?>

    fun observeSubagentTask(conversationId: Uuid, parentId: Uuid, partIndex: Int): Flow<SubagentTask?>
    fun stopSubagent(conversationId: Uuid, parentId: Uuid, runId: Uuid): Boolean
    suspend fun previewSubagentSource(conversationId: Uuid, selection: SourceSelection): List<SourceLine>?

    fun observeAcpPermission(id: Uuid): StateFlow<AcpPermission?>
    fun selectAcpPermission(id: Uuid, request: AcpPermission, option: AcpPermission.Option): Boolean
    suspend fun stopPermission(id: Uuid, request: AcpPermission)
    suspend fun configureAcp(id: Uuid, enable: Boolean, expectedWorkspace: Uuid?)

    val collaboration: CollaborationControls
    fun collaborationDirectory(): Flow<List<ConversationSummary>>
    suspend fun assignmentReceipts(calls: Set<Uuid>): List<InputOrigin.Assignment>
    suspend fun reportReceipts(orders: Set<InputOrigin.Assignment>): List<InputOrigin.Report>
    suspend fun collaborationPeer(id: Uuid, candidate: Uuid?): CollaborationPeer?

    fun observeDebugLeases(observer: Uuid): Flow<Map<Uuid, DebugLease>>
    suspend fun diagnosticCandidates(observer: Uuid): List<Conversation>
    suspend fun prepareDebugGrant(observer: Uuid, target: Uuid): DebugGrantTarget?
    suspend fun startContinuous(observer: Uuid, confirmed: DebugGrantTarget, options: DebugGrantOptions): Boolean
    fun stopContinuous(observer: Uuid, target: Uuid)
    fun handleDebugSendApproval(observerId: Uuid, decision: DebugCardDecision)
    fun handleDebugSendCardShown(observerId: Uuid, toolCallId: String)
    fun diagnosticTargets(observerId: Uuid): List<DebugTargetSnapshot>
    suspend fun authorizeDiagnostics(observerId: Uuid, targetId: Uuid): String?
    fun revokeDiagnostics(observerId: Uuid, targetId: Uuid)
}
