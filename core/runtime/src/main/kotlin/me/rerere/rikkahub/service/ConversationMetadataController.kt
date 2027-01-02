package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.localProblem
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

/**
 * Column-level conversation metadata, configuration, and folder synchronization operations.
 *
 * Active sessions are synchronized through [ConversationSession.updateMetadata]
 * on `committed`, ensuring streaming `preview` overlays are never flushed into persistent rows.
 */
internal class ConversationMetadataController(
    private val catalog: CatalogSource,
    private val conversationStore: ConversationDirectory,
    private val deleteFolderRow: suspend (Uuid) -> Unit,
    private val requestHost: suspend (Uuid) -> Unit,
    private val revoke: (Uuid, Revocation) -> Unit,
    private val sessionManager: ConversationSessionManager,
    private val withLoadedSession: suspend (Uuid, Boolean, suspend (ConversationSession) -> Unit) -> Unit,
) {
    suspend fun configure(id: Uuid, choice: Choice) {
        withLoadedSession(id, true) { session ->
            val incarnation = session.incarnation
            val source = session.committed.value
            if (choice is Choice.Shield && choice.mode > source.hostAccess) {
                check(source.config?.let { it.localProblem == null } == true) { "请先补齐会话配置" }
                check(source.config?.acp == null && source.config?.workspaceId == choice.workspace)
                requestHost(checkNotNull(choice.workspace))
            }
            check(session.updateConfiguration(transform = { current ->
                if (choice is Choice.Shield && choice.mode != HostAccess.OFF) {
                    check((choice.mode <= source.hostAccess || current.config?.let { it.localProblem == null } == true) &&
                        source.assistantId == current.assistantId && source.hostAccess == current.hostAccess) { "请重新确认授权" }
                }
                val next = current.choose(catalog.current, choice)
                current.revocations(next).forEach { revoke(id, it) }
                next
            }, persist = conversationStore::updateConversationConfig, expectedIncarnation = incarnation)) { "会话已变更" }
            session.retainDraft()
        }
    }

    suspend fun updateWorkspaceCwd(conversationId: Uuid, workspaceCwd: String?) {
        withLoadedSession(conversationId, true) { session ->
            session.updateConfiguration(
                transform = { it.copy(workspaceCwd = workspaceCwd) },
                persist = conversationStore::updateConversationConfig,
            )
            session.retainDraft()
        }
    }

    suspend fun updateConversationSystemPrompt(conversationId: Uuid, systemPrompt: String?) {
        withLoadedSession(conversationId, true) { session ->
            check(session.updateConfiguration(
                transform = { it.withCustomPrompt(catalog.current, systemPrompt) },
                persist = conversationStore::updateConversationConfig,
            )) { "会话已变更" }
            session.retainDraft()
        }
    }

    suspend fun updateSupplementalPrompt(conversationId: Uuid, prompt: String?) {
        withLoadedSession(conversationId, true) { session ->
            check(session.updateConfiguration(
                transform = { it.withSupplementalPrompt(catalog.current, prompt) },
                persist = conversationStore::updateConversationConfig,
            )) { "会话已变更" }
            session.retainDraft()
        }
    }

    suspend fun updateTitle(conversationId: Uuid, title: String) {
        withLoadedSession(conversationId, true) { session ->
            if (session.setTitle(title) { conversationStore.updateTitle(conversationId, it) }) session.retainDraft()
        }
    }

    suspend fun toggleConversationPinned(conversationId: Uuid) {
        withLoadedSession(conversationId, false) { session ->
            session.togglePinned { conversationStore.updatePinStatus(conversationId, it) }
        }
    }

    // A move must not race another client removing its target project.
    private val membershipMutex = Mutex()

    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        val needsSessionSync = membershipMutex.withLock {
            if (folderId != null && !conversationStore.folderExists(folderId)) return@withLock false
            if (sessionManager.get(conversationId) == null) {
                if (!conversationStore.updateConversationFolderId(conversationId, folderId)) return@withLock false
                if (sessionManager.get(conversationId) == null) return@withLock false
            }
            true
        }
        if (!needsSessionSync) return
        withLoadedSession(conversationId, false) { session ->
            val expectedIncarnation = session.incarnation
            membershipMutex.withLock {
                session.updateFolder(
                    folderId = folderId,
                    persist = { existsInDatabase ->
                        if (existsInDatabase) {
                            conversationStore.updateConversationFolderId(conversationId, folderId)
                        } else {
                            folderId == null || conversationStore.folderExists(folderId)
                        }
                    },
                    expectedIncarnation = expectedIncarnation,
                )
            }
        }
    }

    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean =
        sessionManager.snapshot().any { it.isGenerating && it.committed.value.folderId == folderId }

    suspend fun deleteFolder(folderId: Uuid) = membershipMutex.withLock {
        deleteFolderRow(folderId)
        withContext(NonCancellable) {
            sessionManager.snapshot()
                .filter { !it.isInitialized || it.committed.value.folderId == folderId }
                .forEach { session -> session.reconcileDeletedFolder(folderId) }
        }
    }
}

internal fun Conversation.withCustomPrompt(settings: ConversationCatalog, text: String?): Conversation {
    val current = bindConfig(settings)
    val config = checkNotNull(current.config)
    // Only an explicit edit can enable previously suppressed text. Migration and switching never call this.
    val prompt = text?.takeIf { it.isNotBlank() }
    return current.copy(
        customSystemPrompt = prompt,
        config = config.copy(overrides = config.overrides.copy(systemPrompt = prompt?.let { true })),
    )
}

internal fun Conversation.withSupplementalPrompt(settings: ConversationCatalog, text: String?): Conversation {
    val current = bindConfig(settings)
    val config = checkNotNull(current.config)
    val prompt = text?.takeIf { it.isNotBlank() }
    return current.copy(config = config.copy(projectPrompt = prompt))
}
