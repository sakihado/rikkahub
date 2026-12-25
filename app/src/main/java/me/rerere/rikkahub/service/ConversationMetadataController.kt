package me.rerere.rikkahub.service

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.withNodeFavorite
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.ProjectRepository
import me.rerere.rikkahub.hostshell.HostPrivilegeManager
import kotlin.uuid.Uuid

/**
 * Column-level conversation metadata, configuration, and folder synchronization operations.
 *
 * Active sessions are synchronized through [ConversationSession.updateMetadata]
 * on `committed`, ensuring streaming `preview` overlays are never flushed into persistent rows.
 */
internal class ConversationMetadataController(
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val projectRepository: ProjectRepository,
    private val hostPrivilegeManager: HostPrivilegeManager?,
    private val workspaceRepository: WorkspaceRepository?,
    private val revoke: (Uuid, Revocation) -> Unit,
    private val sessionManager: ConversationSessionManager,
    private val withLoadedSession: suspend (Uuid, Boolean, suspend (ConversationSession) -> Unit) -> Unit,
) {
    suspend fun configure(id: Uuid, choice: Choice) {
        withLoadedSession(id, true) { session ->
            val incarnation = session.incarnation
            val source = session.committed.value
            if (choice is Choice.Shield && choice.mode > source.hostAccess) {
                check(settingsStore.settingsFlow.value.assistants.any { it.id == source.assistantId }) { "预设已删除，请重新选择" }
                check(!BuildConfig.IS_PLAY_STORE && source.config?.acp == null && source.config?.workspaceId == choice.workspace)
                val workspace = choice.workspace?.let { workspaceRepository?.getById(it.toString()) }
                check(workspace != null && workspace.type == me.rerere.workspace.WorkspaceType.LOCAL.name && workspace.shellStatus == WorkspaceShellStatus.READY.name) {
                    "需要可用的本地工作区"
                }
                check(hostPrivilegeManager?.ensurePrivilegedAccess(interactive = true) == true) { "设备未授予宿主访问" }
                check(workspaceRepository?.getById(workspace.id) == workspace) { "工作区已变更，请重新确认" }
            }
            check(session.updateMetadata(transform = { current ->
                if (choice is Choice.Shield && choice.mode != HostAccess.OFF) {
                    check((choice.mode <= source.hostAccess || settingsStore.settingsFlow.value.assistants.any { it.id == source.assistantId }) &&
                        source.assistantId == current.assistantId && source.hostAccess == current.hostAccess) { "请重新确认授权" }
                }
                val next = current.choose(settingsStore.settingsFlow.value, choice)
                current.revocations(next).forEach { revoke(id, it) }
                next
            }, persist = conversationRepo::updateConversationConfig, expectedIncarnation = incarnation)) { "会话已变更" }
            session.retainDraft()
        }
    }

    suspend fun updateWorkspaceCwd(conversationId: Uuid, workspaceCwd: String?) {
        withLoadedSession(conversationId, true) { session ->
            session.updateMetadata(
                transform = { it.copy(workspaceCwd = workspaceCwd) },
                persist = conversationRepo::updateConversationConfig,
            )
            session.retainDraft()
        }
    }

    suspend fun updateConversationSystemPrompt(conversationId: Uuid, systemPrompt: String?) {
        updateColumn(
            conversationId = conversationId,
            transform = { it.copy(customSystemPrompt = systemPrompt) },
            persist = { conversationRepo.updateCustomSystemPrompt(conversationId, systemPrompt) },
        )
    }

    suspend fun updateTitle(conversationId: Uuid, title: String) {
        updateColumn(
            conversationId = conversationId,
            transform = { it.copy(title = title) },
            persist = { conversationRepo.updateTitle(conversationId, title) },
        )
    }

    suspend fun toggleConversationPinned(conversationId: Uuid) {
        updateExistingMetadata(
            conversationId = conversationId,
            transform = { it.copy(isPinned = !it.isPinned) },
            persist = { conversationRepo.updatePinStatus(conversationId, it.isPinned) },
        )
    }

    // A move must not race another client removing its target project.
    private val membershipMutex = Mutex()

    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) = membershipMutex.withLock {
        if (folderId != null && projectRepository.getById(folderId) == null) return@withLock
        if (sessionManager.get(conversationId) == null) {
            conversationRepo.updateConversationFolderId(conversationId, folderId)
            if (sessionManager.get(conversationId) == null) return@withLock
        }
        updateExistingMetadata(
            conversationId = conversationId,
            transform = { it.copy(folderId = folderId) },
            persist = { conversationRepo.updateConversationFolderId(conversationId, folderId) },
        )
    }

    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean =
        sessionManager.snapshot().any { it.isGenerating && it.committed.value.folderId == folderId }

    suspend fun deleteFolder(folderId: Uuid) = membershipMutex.withLock {
        sessionManager.snapshot()
            .filter { it.isInitialized && it.committed.value.folderId == folderId }
            .forEach { session ->
                session.updateMetadata(
                    transform = { if (it.folderId == folderId) it.copy(folderId = null) else it },
                    persist = {},
                )
            }
        projectRepository.delete(folderId)
    }

    suspend fun setNodeFavorite(conversationId: Uuid, nodeId: Uuid, favorite: Boolean) {
        val session = sessionManager.get(conversationId)?.takeIf { it.isInitialized } ?: return
        session.updateMetadata(transform = { it.withNodeFavorite(nodeId, favorite) }, persist = {})
    }

    private suspend fun updateColumn(
        conversationId: Uuid,
        transform: (Conversation) -> Conversation,
        persist: suspend () -> Unit,
    ) {
        withLoadedSession(conversationId, true) { session ->
            session.updateMetadata(transform, persist = { persist() })
            session.retainDraft()
        }
    }

    private suspend fun updateExistingMetadata(
        conversationId: Uuid,
        transform: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
    ) {
        withLoadedSession(conversationId, false) { session ->
            session.updateMetadata(transform, persist)
        }
    }
}
