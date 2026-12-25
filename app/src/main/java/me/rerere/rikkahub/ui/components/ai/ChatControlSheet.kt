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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.ai.util.HistoryTrimStats
import me.rerere.ai.util.estimateRequestBytes
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.MaintenanceIntent
import me.rerere.rikkahub.data.ai.context.MaintenanceOrigin
import me.rerere.rikkahub.data.ai.context.maintenanceVersion
import me.rerere.rikkahub.data.ai.context.planMaintenance
import me.rerere.rikkahub.data.ai.context.trimPreview
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.components.message.ContextPage
import me.rerere.rikkahub.ui.components.message.LocalContextControls
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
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
    busy: Boolean,
    mcpManager: McpManager,
    attachmentPickerActions: ChatAttachmentPickerActions,
    onStartVoiceMode: (() -> Unit)?,
    onOpenContextPolicy: () -> Unit,
    onCompressContext: (additionalPrompt: String, keepRecentMessages: Int, version: String) -> Unit,
    onCompactAttachments: (keepRecentMessages: Int, version: String) -> Job,
    onTrimHistory: (keepRecentMessages: Int, version: String) -> Job,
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

    val backend by koinInject<me.rerere.rikkahub.hostshell.HostPrivilegeManager>().backendState.collectAsState()
    val mcp by mcpManager.syncingStatus.collectAsState()
    val options by produceState<ConversationOptions?>(null, conversation.id, conversation.assistantId, conversation.config,
        conversation.workspaceCwd, busy, global, workspaces, backend, mcp) {
        value = queryOptions()
    }
    val boundWorkspace = remember(workspaces, assistant.workspaceId) {
        workspaces.find { it.id == assistant.workspaceId?.toString() }
    }
    val showCwd = options?.environment?.workspaceReady == true
    val acp = conversation.config?.acp
    val acpAvailable = options?.canEnableAcp == true

    var page by remember { mutableStateOf(ControlSheetPage.MAIN) }
    var showAcpDialog by remember(boundWorkspace?.id, conversation.workspaceCwd) { mutableStateOf(false) }
    var showCompressDialog by remember { mutableStateOf(false) }
    var showCompactDialog by remember { mutableStateOf(false) }
    var showTrimDialog by remember { mutableStateOf(false) }

    val attachmentStats by produceState(
        initialValue = RequestAttachmentStats.Empty,
        conversation.messageNodes,
        conversation.contextState,
        chatModel,
        provider,
    ) {
        value = withContext(Dispatchers.IO) {
            val history = ContextHistory(conversation)
            val messages = history.active
            RequestAttachmentStats(
                estimate = ContextProjection(history).render().estimateRequestBytes(provider),
                attachments = history.planMaintenance(MaintenanceOrigin.USER, MaintenanceIntent.TRIM_ONLY,
                    provider, model = chatModel ?: Model(), attachmentsOnly = true).attachments,
                trimStats = history.trimPreview(provider),
                windowMessageCount = messages.size,
                maintenanceVersion = history.maintenanceVersion(chatModel, provider),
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
                ControlSheetPage.PRESET -> PresetPickerPage(
                    currentId = conversation.assistantId,
                    presets = settings.assistants,
                    canSwitch = if (busy) false else options?.canSwitch,
                    onPreset = onPreset,
                    onBack = { page = ControlSheetPage.MAIN },
                )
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
                        options = options,
                        onOpenSearch = { page = ControlSheetPage.SEARCH },
                        onOpenMcp = { page = ControlSheetPage.MCP },
                        onOpenExtensions = { page = ControlSheetPage.EXTENSIONS },
                        onOpenLocalTools = { page = ControlSheetPage.LOCAL },
                    )
                    options?.unavailable?.forEach { Text(it) }
                    if (!options?.restore.isNullOrEmpty()) {
                        TextButton(onClick = { page = ControlSheetPage.RESTORE }) { Text("查看并恢复手动选择") }
                    }
                    TextButton(enabled = options?.canSwitch == true, onClick = { page = ControlSheetPage.PRESET }) {
                        val name = assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }
                        Text("${stringResource(R.string.chat_page_switch_preset)} · $name")
                    }
                    WorkEnvironmentSection(
                        conversation = conversation,
                        assistant = assistant,
                        options = options,
                        boundWorkspace = boundWorkspace,
                        showCwd = showCwd,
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
    val version = attachmentStats.maintenanceVersion
    if (showCompressDialog && version != null) {
        val confirmed = remember { version }
        CompressContextDialog(
            onDismiss = {
                showCompressDialog = false
                onDismiss()
            },
            onConfirm = { prompt, keep -> onCompressContext(prompt, keep, confirmed) },
        )
    }
    if (showCompactDialog && version != null) {
        val preview = remember { attachmentStats }
        CompactAttachmentsDialog(
            attachments = preview.attachments,
            totalMessages = preview.windowMessageCount,
            currentBytes = preview.estimate?.bytes ?: 0L,
            limitMb = chatModel?.requestSizeLimitMb ?: 0,
            onDismiss = { showCompactDialog = false },
            onConfirm = { keep -> onCompactAttachments(keep, checkNotNull(preview.maintenanceVersion)) },
        )
    }
    if (showTrimDialog && version != null) {
        val preview = remember { attachmentStats }
        TrimHistoryDialog(
            stats = preview.trimStats ?: HistoryTrimStats.Empty,
            totalMessages = preview.windowMessageCount,
            onDismiss = { showTrimDialog = false },
            onConfirm = { keep -> onTrimHistory(keep, checkNotNull(preview.maintenanceVersion)) },
        )
    }
}

@Composable
internal fun PresetPickerPage(
    currentId: Uuid,
    presets: List<Assistant>,
    canSwitch: Boolean?,
    onPreset: (ConversationAction, (PresetPreview?) -> Unit) -> Unit,
    onBack: () -> Unit,
) {
    var preview by remember(currentId, canSwitch) { mutableStateOf<PresetPreview?>(null) }
    val scroll = rememberScrollState()
    LaunchedEffect(preview) { if (preview != null) scroll.scrollTo(0) }
    Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(16.dp)) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.back)) }
        val choices = presets.filterNot { it.id == currentId }
        when {
            choices.isEmpty() -> Text(stringResource(R.string.chat_page_no_other_presets))
            canSwitch == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            !canSwitch -> Text(stringResource(R.string.chat_page_switch_preset_busy))
            else -> {
                val defaultName = stringResource(R.string.assistant_page_default_assistant)
                preview?.let { plan ->
                    Text(stringResource(R.string.chat_page_switch_preset_preview, plan.name.ifBlank { defaultName }))
                    val search = stringResource(if (plan.search) R.string.chat_page_search_on else R.string.chat_page_search_off)
                    Text(stringResource(R.string.chat_page_preset_tools, plan.tools.size, search, plan.servers.size, plan.skills.size))
                    TextButton(onClick = {
                        preview = null
                        onPreset(ConversationAction.ApplyPreset(plan)) { onBack() }
                    }) { Text(stringResource(R.string.chat_page_confirm_preset)) }
                }
                choices.forEach { option ->
                    TextButton(onClick = { onPreset(ConversationAction.PreviewPreset(option.id)) { preview = it } }) {
                        Text(option.name.ifBlank { defaultName })
                    }
                }
            }
        }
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
