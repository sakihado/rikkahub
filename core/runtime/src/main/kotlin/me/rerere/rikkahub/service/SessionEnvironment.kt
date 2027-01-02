package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.Flow
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.ArchiveReader
import me.rerere.rikkahub.data.ai.subagent.SourceLine
import me.rerere.rikkahub.data.ai.subagent.SourceSelection
import me.rerere.rikkahub.data.ai.subagent.SubagentTask
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.NodeFavoriteTarget
import me.rerere.rikkahub.service.acp.AcpTarget
import kotlin.uuid.Uuid

/** 发给会话收件箱的通知变化, 由 ChatService 转给对应会话; [key] 对应 [QueuedNotice.key] */
sealed interface BackgroundShellNoticeEvent {
    val conversationId: Uuid
    val key: String

    /** 命令自行结束, 或被用户终止 */
    data class Posted(
        override val conversationId: Uuid,
        override val key: String,
        val notice: UIMessagePart.Notice,
    ) : BackgroundShellNoticeEvent

    /** 模型已经读到了全部输出或终止了命令, 还没发出的通知不用再发 */
    data class Withdrawn(
        override val conversationId: Uuid,
        override val key: String,
    ) : BackgroundShellNoticeEvent
}

interface SessionEnvironment {
    val runtimeVersion: String
    fun elapsedMillis(): Long
    val notices: Flow<BackgroundShellNoticeEvent>
    val archives: ArchiveReader
    fun openRecords(uploads: () -> Set<String>, archives: (Uuid, Uuid?) -> LiveArchiveState): ConversationRecords
    fun postTurn(error: (Throwable, Uuid?, String?, ChatErrorSolution?) -> Unit): PostTurnHost
    fun watchDrafts(owner: (Uuid) -> Boolean, orphaned: (Set<String>) -> Unit)
    suspend fun migrateLegacy(retain: suspend (Uuid, Uuid) -> Boolean)
    fun discardDraft(id: Uuid): Set<String>
    suspend fun deleteFolder(id: Uuid)
    suspend fun toggleFavorite(target: NodeFavoriteTarget): Boolean
    suspend fun copying(block: suspend () -> Conversation): Conversation
    suspend fun requestHost(workspace: Uuid)
    fun detachShell(id: Uuid)
    fun clearApprovals(id: Uuid)
    suspend fun killShell(id: Uuid)
    suspend fun acpTarget(chat: Conversation): AcpTarget
    suspend fun collaborationWorkspace(id: String): CollaborationWorkspace?
    suspend fun writeDebug(id: String, name: String, content: String): String?
    suspend fun preview(selection: SourceSelection, current: () -> Pair<SubagentTask, Uuid>?): List<SourceLine>?
}
