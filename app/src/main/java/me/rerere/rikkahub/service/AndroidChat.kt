package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.files.AttachmentCopies
import androidx.core.net.toUri
import android.app.Application
import me.rerere.rikkahub.service.acp.acpTarget
import kotlin.uuid.Uuid
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.subagent.SourceSelection
import me.rerere.rikkahub.data.ai.subagent.SourceLine
import me.rerere.rikkahub.data.ai.subagent.readPreview
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ConversationMetaGenerator
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.history.ToolOutputStore
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.ProjectRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.hostshell.ShellApprovalStore

import me.rerere.rikkahub.data.model.NodeFavoriteTarget
import me.rerere.rikkahub.data.ai.subagent.SubagentTask
import me.rerere.rikkahub.BuildConfig

internal fun androidChatService(
    context: Application,
    appScope: AppScope,
    host: GenerationHost,
    settingsStore: SettingsStore,
    conversationRepo: ConversationRepository,
    requestFactory: ChatRequestFactory,
    memoryConsolidationScheduler: MemoryConsolidationScheduler,
    translationHandler: TranslationHandler,
    metaGenerator: ConversationMetaGenerator,
    favorites: FavoriteRepository,
    filesManager: FilesManager,
    projectRepository: ProjectRepository,
    backgroundShellManager: BackgroundShellManager,
    // [FORK-MERGE-POLICY: DRAFTS & HOST-SHELL] Keep ChatDraftManager + HostShell deps; omit upstream ChatDraftStore.
    chatDraftManager: ChatDraftManager,
    requestHost: suspend (Uuid) -> Unit = { error("Host unavailable") },
    shellApprovalStore: ShellApprovalStore? = null,
    diagnostics: ChatDiagnostics,
    workspaceRepository: WorkspaceRepository? = null,
    copies: AttachmentCopies = AttachmentCopies(),
): ChatService = ChatService(
    appScope, host, SettingsSource(settingsStore), requestFactory, diagnostics,
    object : SessionEnvironment {
        override val runtimeVersion = BuildConfig.VERSION_NAME
        override fun elapsedMillis() = android.os.SystemClock.elapsedRealtime()
        override val notices get() = backgroundShellManager.noticeEvents
        override val archives get() = ToolOutputStore(context)

        override fun openRecords(uploads: () -> Set<String>, archives: (Uuid, Uuid?) -> LiveArchiveState) =
            DatabaseConversationStore(
                context = context,
                appScope = appScope,
                conversationRepo = conversationRepo,
                copies = copies,
                settingsUrls = settingsStore::attachmentReferences,
                memoryUrls = { uploads() + chatDraftManager.allReferencedLocalFileUrls() },
                archiveState = archives,
                deleteUpload = filesManager::deleteUploadedFile,
                copyUpload = { url -> filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()?.toString() ?: url },
            )

        override fun postTurn(error: (Throwable, Uuid?, String?, ChatErrorSolution?) -> Unit) =
            ServicePostTurnHost(context, settingsStore, conversationRepo, metaGenerator, translationHandler,
                memoryConsolidationScheduler, error)

        override fun watchDrafts(owner: (Uuid) -> Boolean, orphaned: (Set<String>) -> Unit) {
            chatDraftManager.setConversationOwnerCheck(owner)
            chatDraftManager.setOrphanAttachmentHandler(orphaned)
            settingsStore.onAttachmentsRemoved = orphaned
        }

        override suspend fun migrateLegacy(retain: suspend (Uuid, Uuid) -> Boolean) = chatDraftManager.migrateLegacy(retain)
        override fun discardDraft(id: Uuid) = chatDraftManager.discard(DraftKey.Conversation(id))
        override suspend fun deleteFolder(id: Uuid) { projectRepository.delete(id) }
        override suspend fun toggleFavorite(target: NodeFavoriteTarget) = favorites.toggle(target)

        override suspend fun copying(block: suspend () -> Conversation) = copies.copying { block() }
        override suspend fun requestHost(workspace: Uuid) = requestHost.invoke(workspace)
        override fun detachShell(id: Uuid) { backgroundShellManager.detachConversation(id, appScope) }
        override fun clearApprovals(id: Uuid) { shellApprovalStore?.clearConversation(id.toString()) }
        override suspend fun killShell(id: Uuid) { backgroundShellManager.killConversation(id) }
        override suspend fun acpTarget(chat: Conversation) = workspaceRepository.acpTarget(chat)
        override suspend fun collaborationWorkspace(id: String) = workspaceRepository?.getById(id)?.collaborationWorkspace()
        override suspend fun writeDebug(id: String, name: String, content: String) =
            workspaceRepository?.writeLocalDebugFile(id, name, content)

        override suspend fun preview(selection: SourceSelection, current: () -> Pair<SubagentTask, Uuid>?): List<SourceLine>? {
            val workspaces = workspaceRepository ?: return null
            return selection.readPreview(current, workspaces::getById, workspaces::readDiscoveredText)
        }
    },
)

internal suspend fun FavoriteRepository.toggle(target: NodeFavoriteTarget): Boolean {
    val remove = isNodeFavorited(target.conversationId, target.nodeId)
    if (remove) removeNodeFavorite(target.conversationId, target.nodeId) else addNodeFavorite(target)
    return !remove
}
