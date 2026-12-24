package me.rerere.rikkahub.ui.components.ai

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.ai.util.HistoryTrimStats
import me.rerere.ai.util.estimateRequestBytes
import me.rerere.ai.util.listAttachments
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.trimPreview
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Project
import me.rerere.rikkahub.data.model.getStoredAssistantOf
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.acp.supportsAcp
import me.rerere.rikkahub.ui.components.message.ContextPage
import me.rerere.rikkahub.ui.components.message.LocalContextControls
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private enum class ControlSheetPage {
    MAIN,
    SEARCH,
    SEARCH_PROVIDER,
    MCP,
    EXTENSIONS,
    WORKSPACE,
    CWD,
}

private val ControlSheetPage.parent: ControlSheetPage
    get() = when (this) {
        ControlSheetPage.SEARCH_PROVIDER -> ControlSheetPage.SEARCH
        else -> ControlSheetPage.MAIN
    }

@Composable
internal fun ChatControlSheet(
    conversation: Conversation,
    assistant: Assistant,
    chatModel: Model?,
    project: Project?,
    mcpManager: McpManager,
    attachmentPickerActions: ChatAttachmentPickerActions,
    onStartVoiceMode: (() -> Unit)?,
    onOpenContextPolicy: () -> Unit,
    onCompressContext: (additionalPrompt: String, keepRecentMessages: Int) -> Unit,
    onCompactAttachments: (keepRecentMessages: Int) -> Job,
    onTrimHistory: (keepRecentMessages: Int) -> Job,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateWorkspaceCwd: (String?) -> Unit,
    onUpdateWorkspaceHostAccess: (Boolean) -> Unit,
    onConfigureAcp: (Boolean, Uuid?) -> Unit,
    onUpdateSearchMode: (SearchMode) -> Unit,
    onUpdateSearchService: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val settings = LocalSettings.current
    val provider = chatModel?.findProvider(providers = settings.providers)
    val navController = LocalNavController.current
    val contextControls = LocalContextControls.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    val workspaces by workspaceRepository.listFlow().collectAsState(initial = emptyList())

    val boundWorkspace = remember(workspaces, assistant.workspaceId) {
        workspaces.find { it.id == assistant.workspaceId?.toString() }
    }
    val storedAssistant = remember(settings, conversation) { settings.getStoredAssistantOf(conversation) }
    val showCwd = boundWorkspace != null && boundWorkspace.shellStatus == WorkspaceShellStatus.READY.name
    val showHostAccess = conversation.config?.acp == null && boundWorkspace != null && !boundWorkspace.isSsh() &&
        boundWorkspace.shellStatus == WorkspaceShellStatus.READY.name
    val acp = conversation.config?.acp
    val acpAvailable = boundWorkspace.supportsAcp() && !conversation.workspaceHostAccess

    var page by remember { mutableStateOf(ControlSheetPage.MAIN) }
    var showAcpDialog by remember(boundWorkspace?.id, conversation.workspaceCwd) { mutableStateOf(false) }
    var showCompressDialog by remember { mutableStateOf(false) }
    var showCompactDialog by remember { mutableStateOf(false) }
    var showTrimDialog by remember { mutableStateOf(false) }

    val attachmentStats by produceState(
        initialValue = RequestAttachmentStats.Empty,
        conversation.messageNodes,
        conversation.contextState,
        provider,
    ) {
        value = withContext(Dispatchers.IO) {
            val history = ContextHistory(conversation)
            val messages = history.active
            RequestAttachmentStats(
                estimate = ContextProjection(history).render().estimateRequestBytes(provider),
                attachments = messages.listAttachments(provider),
                trimStats = history.trimPreview(provider),
                windowMessageCount = messages.size,
            )
        }
    }

    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )

    ModalBottomSheet(
        sheetState = sheetState,
        onDismissRequest = onDismiss,
    ) {
        BackHandler(enabled = page != ControlSheetPage.MAIN) {
            page = page.parent
        }
        AnimatedContent(
            targetState = page,
            transitionSpec = {
                if (targetState > initialState) {
                    slideInHorizontally { it } + fadeIn() togetherWith
                        slideOutHorizontally { -it } + fadeOut()
                } else {
                    slideInHorizontally { -it } + fadeIn() togetherWith
                        slideOutHorizontally { it } + fadeOut()
                }
            },
            label = "ChatControlSheetPage",
        ) { currentPage ->
            when (currentPage) {
                ControlSheetPage.SEARCH -> SearchPickerPage(
                    enableSearch = assistant.enableWebSearch,
                    settings = settings,
                    model = chatModel,
                    onUpdateSearchMode = onUpdateSearchMode,
                    onSelectProvider = { page = ControlSheetPage.SEARCH_PROVIDER },
                    onBack = { page = ControlSheetPage.MAIN },
                    onDismissAll = onDismiss,
                )

                ControlSheetPage.SEARCH_PROVIDER -> SearchProviderPicker(
                    settings = settings,
                    onUpdateSearchService = { index ->
                        onUpdateSearchService(index)
                        page = ControlSheetPage.SEARCH
                    },
                    onBack = { page = ControlSheetPage.SEARCH },
                )

                ControlSheetPage.MCP -> McpPickerPage(
                    assistant = assistant,
                    servers = settings.mcpServers,
                    mcpManager = mcpManager,
                    onUpdateAssistant = onUpdateAssistant,
                    onBack = { page = ControlSheetPage.MAIN },
                )

                ControlSheetPage.EXTENSIONS -> ExtensionPickerPage(
                    assistant = assistant,
                    settings = settings,
                    onUpdateAssistant = onUpdateAssistant,
                    onBack = { page = ControlSheetPage.MAIN },
                    onDismissAll = onDismiss,
                )

                ControlSheetPage.WORKSPACE -> WorkspaceSelectPage(
                    assistant = assistant,
                    workspaces = workspaces,
                    onSelect = { workspaceId ->
                        val newId = workspaceId?.let(Uuid::parse)
                        if (newId != assistant.workspaceId) {
                            onUpdateAssistant(assistant.copy(workspaceId = newId))
                        }
                        page = ControlSheetPage.MAIN
                    },
                    onManage = {
                        onDismiss()
                        navController.navigate(Screen.Workspaces)
                    },
                    onBack = { page = ControlSheetPage.MAIN },
                )

                ControlSheetPage.CWD -> if (boundWorkspace != null) {
                    WorkspaceCwdPickerPage(
                        workspaceId = boundWorkspace.id,
                        workspaceDir = boundWorkspace.workspaceDir(),
                        currentCwd = conversation.workspaceCwd,
                        onSelectCwd = onUpdateWorkspaceCwd,
                        onBack = { page = ControlSheetPage.MAIN },
                    )
                }

                ControlSheetPage.MAIN -> Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AddContentSection(
                        provider = provider,
                        attachmentPickerActions = attachmentPickerActions,
                        onStartVoiceMode = onStartVoiceMode,
                    )
                    ModelAndToolsSection(
                        conversation = conversation,
                        assistant = assistant,
                        chatModel = chatModel,
                        settings = settings,
                        mcpManager = mcpManager,
                        onOpenSearch = { page = ControlSheetPage.SEARCH },
                        onOpenMcp = { page = ControlSheetPage.MCP },
                        onOpenExtensions = { page = ControlSheetPage.EXTENSIONS },
                        onOpenLocalTools = {
                            onDismiss()
                            navController.navigate(Screen.AssistantLocalTool(assistant.id.toString()))
                        },
                    )
                    WorkEnvironmentSection(
                        conversation = conversation,
                        assistant = assistant,
                        storedAssistant = storedAssistant,
                        project = project,
                        boundWorkspace = boundWorkspace,
                        showCwd = showCwd,
                        showHostAccess = showHostAccess,
                        acp = acp,
                        acpAvailable = acpAvailable,
                        onOpenWorkspaceSelect = {
                            if (workspaces.isEmpty()) {
                                onDismiss()
                                navController.navigate(Screen.Workspaces)
                            } else {
                                page = ControlSheetPage.WORKSPACE
                            }
                        },
                        onOpenWorkspaceDetail = { id ->
                            onDismiss()
                            navController.navigate(Screen.WorkspaceDetail(id))
                        },
                        onOpenWorkspaceTerminal = { id ->
                            onDismiss()
                            navController.navigate(Screen.WorkspaceTerminal(id))
                        },
                        onOpenCwd = { page = ControlSheetPage.CWD },
                        onUpdateWorkspaceHostAccess = onUpdateWorkspaceHostAccess,
                        onOpenAcpDialog = { showAcpDialog = true },
                    )
                    ContextMaintenanceSection(
                        conversation = conversation,
                        chatModel = chatModel,
                        attachmentStats = attachmentStats,
                        onOpenOverview = contextControls?.let {
                            {
                                onDismiss()
                                it.open(ContextPage.Overview)
                            }
                        },
                        onOpenContextPolicy = onOpenContextPolicy,
                        onOpenCompress = { showCompressDialog = true },
                        onOpenCompactAttachments = { showCompactDialog = true },
                        onOpenTrimHistory = { showTrimDialog = true },
                    )
                }
            }
        }
    }

    if (showAcpDialog) {
        AcpSetupDialog(
            workspace = boundWorkspace?.name.orEmpty(),
            cwd = conversation.workspaceCwd ?: "/workspace",
            available = acpAvailable,
            selected = acp != null,
            onSelect = { enable ->
                showAcpDialog = false
                onConfigureAcp(enable, assistant.workspaceId)
                onDismiss()
            },
            onDismiss = { showAcpDialog = false },
        )
    }
    if (showCompressDialog) {
        CompressContextDialog(
            onDismiss = {
                showCompressDialog = false
                onDismiss()
            },
            onConfirm = onCompressContext,
        )
    }
    if (showCompactDialog) {
        CompactAttachmentsDialog(
            attachments = attachmentStats.attachments,
            currentBytes = attachmentStats.estimate?.bytes ?: 0L,
            limitMb = chatModel?.requestSizeLimitMb ?: 0,
            onDismiss = { showCompactDialog = false },
            onConfirm = onCompactAttachments,
        )
    }
    if (showTrimDialog) {
        TrimHistoryDialog(
            stats = attachmentStats.trimStats ?: HistoryTrimStats.Empty,
            totalMessages = attachmentStats.windowMessageCount,
            onDismiss = { showTrimDialog = false },
            onConfirm = onTrimHistory,
        )
    }
}
