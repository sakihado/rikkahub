package me.rerere.rikkahub.ui.components.ai

import me.rerere.rikkahub.data.ai.localProblem
import me.rerere.rikkahub.data.ai.localTarget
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
import androidx.compose.material3.MaterialTheme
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
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.dataAccess
import me.rerere.rikkahub.data.ai.replayParams
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.ai.util.RequestSizeEstimate
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.isAttachmentPart
import me.rerere.ai.util.isOmitted
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.context.ContextProjection
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import me.rerere.rikkahub.data.ai.context.MaintenancePreview
import me.rerere.rikkahub.data.ai.context.RequestMeter
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.ai.targetFor
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.SearchMode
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
    previewMaintenance: suspend (MaintenanceOptions) -> MaintenancePreview,
    onMaintain: (ConversationAction.Maintain) -> Unit,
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
    val target = remember(settings, conversation.id, conversation.assistantId, conversation.config) { settings.localTarget(conversation) }
    val provider = target?.setting
    val contextControls = LocalContextControls.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    val requestMeter: RequestMeter = koinInject()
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
    var showMaintenance by remember(conversation.id) { mutableStateOf(false) }
    val estimate by produceState<RequestSizeEstimate?>(null, conversation, settings, target, requestMeter) {
        value = withContext(Dispatchers.IO) {
            val params = target.replayParams(conversation.bindConfig(settings))
            val history = ContextProjection(ContextHistory(conversation, settings.dataAccess(conversation))).render()
            // The wire view contains placeholders instead of omitted attachments. Count
            // user controls on the visible originals, not on their protocol representation.
            var count = 0
            var omitted = 0
            fun countAttachment(part: UIMessagePart) {
                if (!part.isAttachmentPart()) return
                count++
                if (part.isOmitted()) omitted++
            }
            for (message in history) for (part in message.parts) {
                if (part is UIMessagePart.Tool && part.isLocallyOwned) part.output.forEach(::countAttachment)
                else countAttachment(part)
            }
            requestMeter.estimateHistoryBytes(history.requestHistory().expandNotices(), provider, params)
                .copy(attachmentCount = count, omittedCount = omitted)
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
                    repair = conversation.config?.localProblem != null,
                    presets = settings.assistants,
                    canSwitch = if (busy) false else options?.canSwitch,
                    onPreset = onPreset,
                    onBack = { page = ControlSheetPage.MAIN },
                )
                ControlSheetPage.SEARCH -> options?.let { current ->
                    SearchPickerPage(
                        options = current,
                        settings = settings,
                        onUpdateSearchMode = onUpdateSearchMode,
                        onSelectProvider = { page = ControlSheetPage.SEARCH_PROVIDER },
                        onBack = { page = ControlSheetPage.MAIN },
                        onDismissAll = onDismiss,
                    )
                }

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
                        estimate = estimate,
                        destination = provider?.name?.takeIf { acp == null },
                        ocr = if (chatModel != null && Modality.IMAGE !in chatModel.inputModalities && acp == null)
                            settings.findModelById(settings.ocrModelId)?.let { settings.targetFor(it)?.setting?.name } else null,
                        onOpenOverview = contextControls?.let {
                            {
                                onDismiss()
                                it.open(ContextPage.Overview)
                            }
                        },
                        onOpenContextPolicy = onOpenContextPolicy,
                        onOpenMaintenance = if (busy || acp != null) null else ({ showMaintenance = true }),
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
    if (showMaintenance) {
        MaintenanceDialog(
            busy = busy,
            preview = previewMaintenance,
            onDismiss = { showMaintenance = false },
            onApply = { action ->
                onMaintain(action)
                onDismiss()
            },
        )
    }
}

@Composable
internal fun PresetPickerPage(
    currentId: Uuid,
    repair: Boolean = false,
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
        val choices = if (repair) presets else presets.filterNot { it.id == currentId }
        when {
            choices.isEmpty() -> Text(stringResource(R.string.chat_page_no_other_presets))
            canSwitch == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            !canSwitch -> Text(stringResource(R.string.chat_page_switch_preset_busy))
            else -> {
                val defaultName = stringResource(R.string.assistant_page_default_assistant)
                preview?.let { plan ->
                    Text(stringResource(R.string.chat_page_switch_preset_preview, plan.name.ifBlank { defaultName }))
                    val retained = stringResource(R.string.chat_preset_access_retained)
                    val off = stringResource(R.string.chat_preset_access_off)
                    Text(stringResource(
                        R.string.chat_preset_data_access,
                        if (plan.impact.memoryAuthorized) retained else off,
                        if (plan.impact.historyAuthorized) retained else off,
                    ))
                    Text(stringResource(when (plan.prompt) {
                        PresetPreview.Prompt.KEEP_OVERRIDE -> R.string.chat_preset_keep_prompt
                        PresetPreview.Prompt.USE_TEMPLATE -> R.string.chat_preset_use_prompt
                        PresetPreview.Prompt.KEEP_INACTIVE -> R.string.chat_preset_inactive_prompt
                    }))
                    val search = stringResource(when (plan.search) {
                        SearchMode.OFF -> R.string.chat_page_search_off
                        SearchMode.EXTERNAL -> R.string.chat_preset_search_external
                        SearchMode.BUILT_IN -> R.string.chat_preset_search_builtin
                    })
                    Text(stringResource(R.string.chat_page_preset_tools, plan.tools.size, search, plan.servers.size, plan.skills.size))
                    plan.searchUnavailable?.let { reason ->
                        Text(reason, color = MaterialTheme.colorScheme.error)
                    }
                    TextButton(onClick = {
                        preview = null
                        onPreset(ConversationAction.ApplyPreset(plan)) { onBack() }
                    }) { Text(stringResource(R.string.chat_page_confirm_preset)) }
                }
                choices.forEach { option ->
                    TextButton(onClick = { onPreset(ConversationAction.PreviewPreset(option.id)) { preview = it } }) {
                        Text((if (option.id == currentId) "重新应用 · " else "") + option.name.ifBlank { defaultName })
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
        Choice.Field.SEARCH -> "联网搜索"
        Choice.Field.SEARCH_SERVICE -> "搜索服务"
        Choice.Field.TARGET -> "委派目标"
    }
    is Choice.Local -> "本地工具 · ${option::class.simpleName}"
    is Choice.Server -> "MCP · ${settings.mcpServers.find { it.id == id }?.commonOptions?.name ?: id}"
    is Choice.Skill -> "技能 · $name"
    is Choice.Quick -> "快捷消息 · ${settings.quickMessages.find { it.id == id }?.title ?: id}"
    else -> error("Not a reset command")
}
