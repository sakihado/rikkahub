package me.rerere.rikkahub.ui.components.ai

import me.rerere.rikkahub.service.ConversationOptions
import me.rerere.rikkahub.service.PresetPreview
import me.rerere.rikkahub.service.ConversationAction
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantLocalToolContent
import me.rerere.rikkahub.service.Choice
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.PaddingValues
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
    LOCAL,
    PRESET,
    RESTORE,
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
    onChoice: (Choice) -> Unit,
    onUpdateWorkspaceCwd: (String?) -> Unit,
    onPreset: (ConversationAction, (PresetPreview?) -> Unit) -> Unit,
    queryOptions: suspend () -> ConversationOptions,
    onConfigureAcp: (Boolean, Uuid?) -> Unit,
    onUpdateSearchMode: (SearchMode) -> Unit,
    onDismiss: () -> Unit,
) {
    val global = LocalSettings.current
    val navController = LocalNavController.current
    val settings = remember(global, conversation.config?.searchService) {
        global.copy(searchServiceSelected = global.searchServices.indexOfFirst { it.id == conversation.config?.searchService })
    }
    val provider = chatModel?.findProvider(providers = settings.providers)
    val contextControls = LocalContextControls.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    val workspaces by workspaceRepository.listFlow().collectAsState(initial = emptyList())

    val options by produceState<ConversationOptions?>(null, conversation.config, global, workspaces) {
        value = queryOptions()
    }
    val boundWorkspace = remember(workspaces, assistant.workspaceId) {
        workspaces.find { it.id == assistant.workspaceId?.toString() }
    }
    val storedAssistant = remember(settings, conversation) { settings.getStoredAssistantOf(conversation) }
    val showCwd = boundWorkspace != null && boundWorkspace.shellStatus == WorkspaceShellStatus.READY.name
    val showHostAccess = conversation.config?.acp == null && boundWorkspace != null && !boundWorkspace.isSsh() &&
        boundWorkspace.shellStatus == WorkspaceShellStatus.READY.name
    val acp = conversation.config?.acp
    val acpAvailable = boundWorkspace.supportsAcp() && !conversation.workspaceHostAccess

    var preview by remember { mutableStateOf<PresetPreview?>(null) }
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
                ControlSheetPage.RESTORE -> Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                    TextButton(onClick = { page = ControlSheetPage.MAIN }) { Text("返回") }
                    Text("以下为手动选择，其余沿用创建或切换时的默认值。点击单项恢复。")
                    options?.restore?.forEach { choice ->
                        TextButton(onClick = { onChoice(choice) }) { Text(choice.restoreLabel(settings)) }
                    }
                }
                ControlSheetPage.LOCAL -> Column {
                    TextButton(onClick = { page = ControlSheetPage.MAIN }) { Text("返回") }
                    TextButton(enabled = options?.canReapply == true, onClick = { onChoice(Choice.ReapplyTools) }) { Text("重新应用预设默认工具") }
                    AssistantLocalToolContent(PaddingValues(0.dp), assistant, onChoice = onChoice)
                }
                ControlSheetPage.PRESET -> Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                    TextButton(onClick = { page = ControlSheetPage.MAIN }) { Text("返回") }
                    preview?.let { plan ->
                        Text("切换至 ${plan.name} · 保留模型、工作区及手动选择，终止后台命令并清除宿主授权和 ACP。跨会话记忆和检索停用。")
                        Text("本地工具 ${plan.tools.size} · 搜索 ${if (plan.search) "开" else "关"} · MCP ${plan.servers.size} · Skills ${plan.skills.size}")
                        TextButton(onClick = {
                            preview = null
                            onPreset(ConversationAction.ApplyPreset(plan)) { page = ControlSheetPage.MAIN }
                        }) { Text("确认切换") }
                    }
                    settings.assistants.filterNot { it.id == assistant.id }.forEach { option ->
                        TextButton(onClick = { onPreset(ConversationAction.PreviewPreset(option.id)) { preview = it } }) {
                            Text(option.name.ifBlank { "默认预设" })
                        }
                    }
                }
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
                        onChoice(ConversationAction.Configure(searchService = settings.searchServices[index].id))
                        page = ControlSheetPage.SEARCH
                    },
                    onBack = { page = ControlSheetPage.SEARCH },
                )

                ControlSheetPage.MCP -> McpPickerPage(
                    assistant = assistant,
                    servers = settings.mcpServers,
                    mcpManager = mcpManager,
                    onChoice = onChoice,
                    onBack = { page = ControlSheetPage.MAIN },
                )

                ControlSheetPage.EXTENSIONS -> ExtensionPickerPage(
                    assistant = assistant,
                    settings = settings,
                    onChoice = onChoice,
                    onBack = { page = ControlSheetPage.MAIN },
                    onDismissAll = onDismiss,
                )

                ControlSheetPage.WORKSPACE -> WorkspaceSelectPage(
                    assistant = assistant,
                    workspaces = workspaces,
                    onSelect = { workspaceId ->
                        val newId = workspaceId?.let(Uuid::parse)
                        if (newId != assistant.workspaceId) {
                            onChoice(Choice.Workspace(newId))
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
                        onOpenLocalTools = { page = ControlSheetPage.LOCAL },
                    )
                    options?.unavailable?.forEach { Text(it) }
                    if (!options?.restore.isNullOrEmpty()) {
                        TextButton(onClick = { page = ControlSheetPage.RESTORE }) { Text("查看并恢复手动选择") }
                    }
                    TextButton(onClick = { preview = null; page = ControlSheetPage.PRESET }) {
                        Text("切换预设 · ${assistant.name.ifBlank { "默认预设" }}")
                    }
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
                        onChoice = onChoice,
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

private fun Choice.restoreLabel(settings: me.rerere.rikkahub.data.datastore.Settings) = when (this) {
    is Choice.Restore -> when (field) {
        Choice.Field.MODEL -> "模型"
        Choice.Field.REASONING -> "推理级别"
        Choice.Field.WEB -> "联网搜索"
        Choice.Field.BUILT_IN -> "内置搜索"
        Choice.Field.SEARCH_SERVICE -> "搜索服务"
        Choice.Field.TARGET -> "委派目标"
    }
    is Choice.Local -> "本地工具 · ${option::class.simpleName}"
    is Choice.Server -> "MCP · ${settings.mcpServers.find { it.id == id }?.commonOptions?.name ?: id}"
    is Choice.Skill -> "技能 · $name"
    is Choice.Quick -> "快捷消息 · ${settings.quickMessages.find { it.id == id }?.title ?: id}"
    else -> error("Not a reset command")
}
