package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.ai.localProblem
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.datastore.ConversationSortOrder
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ConversationFilter
import me.rerere.rikkahub.data.model.ConversationSummary
import me.rerere.rikkahub.data.model.Project
import me.rerere.rikkahub.data.model.ProjectScope
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.ProjectRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.service.ConversationAction
import me.rerere.rikkahub.service.ConversationFacade
import me.rerere.rikkahub.service.PresetPreview
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.utils.navigateToChatPage
import org.koin.androidx.compose.koinViewModel
import java.time.LocalDate
import kotlin.uuid.Uuid

/** Browsing has no reference to the active chat, navigator, or settings writer. */
internal class ConversationBrowser {
    private val selection = MutableStateFlow(ConversationFilter())
    val filter = selection.asStateFlow()

    fun pages(
        settings: Flow<Settings>,
        query: (ConversationFilter, ConversationSortOrder) -> Flow<PagingData<ConversationSummary>>,
        dateLabel: (LocalDate) -> String,
    ): Flow<PagingData<ConversationListItem>> {
        val sortOrder = settings.map { it.displaySetting.conversationSortOrder }.distinctUntilChanged()
        return combine(filter, sortOrder, ::Pair).flatMapLatest { (scope, order) ->
            query(scope, order).map { page -> page.withConversationHeaders(order, dateLabel) }
        }
    }

    fun select(scope: ProjectScope) = selection.update { it.copy(scope = scope) }

    fun selectPreset(id: Uuid?) = selection.update { it.copy(assistantId = id) }

    fun reconcileProjects(projects: List<Project>) = selection.update { filter ->
        if (filter.projectId != null && projects.none { it.id == filter.projectId }) {
            filter.copy(scope = ProjectScope.All)
        } else filter
    }

    fun reconcilePresets(ids: Set<Uuid>) = selection.update { filter ->
        if (filter.assistantId != null && filter.assistantId !in ids) filter.copy(assistantId = null) else filter
    }
}

@Composable
internal fun directoryViewModel(): ChatDrawerVM =
    koinViewModel(viewModelStoreOwner = LocalContext.current as ComponentActivity)

internal fun Navigator.newDirectoryChat(filter: ConversationFilter, assistantId: Uuid? = filter.assistantId) {
    navigateToChatPage(this, assistantId = assistantId, projectId = filter.projectId)
}

class ChatDrawerVM(
    context: Application,
    private val settingsStore: SettingsStore,
    conversationRepo: ConversationRepository,
    private val projectRepo: ProjectRepository,
    private val chatService: ConversationFacade,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
    private val savedStateHandle: SavedStateHandle,
    workspaceRepo: WorkspaceRepository,
) : ViewModel() {
    internal val browser = ConversationBrowser()
    private val subscribed = SharingStarted.WhileSubscribed(5000)
    val projects = projectRepo.projects.onEach(browser::reconcileProjects)
        .stateIn(viewModelScope, subscribed, emptyList())
    val workspaces = workspaceRepo.listFlow().map { rows -> rows.associate { Uuid.parse(it.id) to it.name } }
        .stateIn(viewModelScope, subscribed, emptyMap())
    val generatingIds = chatService.getConversationJobs().map { it.keys }
        .stateIn(viewModelScope, subscribed, emptySet())

    val conversations = browser.pages(
        settingsStore.settingsFlow, conversationRepo::directoryPaging, context::conversationDateLabel,
    ).cachedIn(viewModelScope)

    // Separate pager: never inherit the drawer's active project, preset or sort order.
    val archivedConversations = conversationRepo.archivedPaging()

    init {
        viewModelScope.launch {
            settingsStore.settingsFlow.map { settings -> settings.assistants.map { it.id }.toSet() }
                .distinctUntilChanged().collect(browser::reconcilePresets)
        }
    }

    fun memoryDreaming(assistant: Assistant) = memoryConsolidationScheduler.statusOf(assistant.memoryId)
        .map { it.running }

    val scrollIndex: Int get() = savedStateHandle["scrollIndex"] ?: 0
    val scrollOffset: Int get() = savedStateHandle["scrollOffset"] ?: 0

    fun saveScrollPosition(index: Int, offset: Int) {
        savedStateHandle["scrollIndex"] = index
        savedStateHandle["scrollOffset"] = offset
    }

    fun sortBy(order: ConversationSortOrder) {
        viewModelScope.launch {
            settingsStore.update { it.copy(displaySetting = it.displaySetting.copy(conversationSortOrder = order)) }
        }
    }

    fun saveProject(project: Project, create: Boolean) {
        if (project.name.isBlank()) return
        viewModelScope.launch {
            if (create) projectRepo.create(project) else projectRepo.update(project)
        }
    }

    fun deleteProject(id: Uuid): Boolean {
        if (chatService.hasGeneratingConversationInFolder(id)) return false
        viewModelScope.launch { chatService.deleteFolder(id) }
        return true
    }

    fun move(id: Uuid, projectId: Uuid?) {
        viewModelScope.launch { chatService.moveConversationToFolder(id, projectId) }
    }

    internal data class PresetTarget(val assistantId: Uuid, val canSwitch: Boolean, val repair: Boolean)

    internal fun presetTarget(id: Uuid) = flow {
        // Keep an off-screen conversation loaded: confirmation checks the exact revision previewed.
        chatService.addConversationReference(id)
        try {
            chatService.getGenerationJobStateFlow(id).collect {
                val options = checkNotNull(chatService.perform(id, ConversationAction.Options).options)
                val current = chatService.observeCommitted(id).value
                emit(PresetTarget(current.assistantId, options.canSwitch, options.selected.localProblem != null))
            }
        } finally {
            chatService.removeConversationReference(id)
        }
    }

    internal fun preset(id: Uuid, action: ConversationAction, onResult: (Result<PresetPreview?>) -> Unit) {
        require(action is ConversationAction.PreviewPreset || action is ConversationAction.ApplyPreset)
        viewModelScope.launch {
            val result: Result<PresetPreview?> = try {
                Result.success(chatService.perform(id, action).preset)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            onResult(result)
        }
    }

    fun togglePinned(id: Uuid) {
        viewModelScope.launch { chatService.toggleConversationPinned(id) }
    }

    fun regenerateTitle(id: Uuid) {
        viewModelScope.launch { chatService.generateTitle(id, force = true) }
    }

    fun setArchived(id: Uuid, archived: Boolean, onResult: (Boolean) -> Unit) =
        archiveAction(id, ConversationAction.SetArchived(archived), onResult)

    fun deleteArchived(id: Uuid, onResult: (Boolean) -> Unit) =
        archiveAction(id, ConversationAction.DeleteArchived, onResult)

    private fun archiveAction(id: Uuid, action: ConversationAction, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            try {
                chatService.perform(id, action)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onResult(false)
                return@launch
            }
            onResult(true)
        }
    }

    fun deleteConversation(id: Uuid) = viewModelScope.launch { chatService.deleteConversation(id) }
}
