package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.localTarget
import me.rerere.rikkahub.data.ai.localProblem
import me.rerere.rikkahub.data.ai.context.inputCapacity
import me.rerere.rikkahub.data.ai.context.RequestMeter
import me.rerere.rikkahub.data.ai.displayUsage
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import me.rerere.rikkahub.service.RunningExecution
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.CollaborationSnapshot
import me.rerere.rikkahub.service.WorkPhase
import me.rerere.rikkahub.data.datastore.ChatScrollMode
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.BackgroundShellStatus
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ConversationDisplay
import me.rerere.rikkahub.service.SessionActivity
import me.rerere.rikkahub.ui.components.ai.AcpPermissionDialog
import me.rerere.rikkahub.ui.components.ai.BackgroundTasksSheet
import me.rerere.rikkahub.ui.components.ai.ChatControlSheet
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.ui.components.ai.ChatInput
import me.rerere.rikkahub.ui.components.ai.ContextPolicyPicker
import me.rerere.rikkahub.data.model.SearchMode
import me.rerere.rikkahub.ui.components.ai.completion.WorkspaceCompletionProvider
import me.rerere.rikkahub.ui.components.ai.rememberChatAttachmentPickerActions
import me.rerere.rikkahub.ui.components.message.ContextHost
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.pages.home.isHomeTwoPane
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.ui.components.RikkaConfirmDialog
import me.rerere.ui.toast.ToastType
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import kotlin.uuid.Uuid

@Composable
fun ChatPage(
    id: Uuid,
    text: String?,
    files: List<Uri>,
    nodeId: Uuid? = null,
    assistantId: Uuid? = null,
    projectId: Uuid? = null,
) {
    val vm: ChatVM = koinViewModel(
        parameters = {
            // [FORK-MERGE-POLICY: DRAFTS] Forward assistantId + share init payloads through ChatVMArgs.
            parametersOf(
                ChatVMArgs(
                    id = id.toString(),
                    assistantId = assistantId?.toString(),
                    projectId = projectId?.toString(),
                    initText = text,
                    initFiles = files,
                )
            )
        }
    )
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    val setting by vm.settings.collectAsStateWithLifecycle()
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    val execution by vm.execution.collectAsStateWithLifecycle()
    val processingStatus by vm.processingStatus.collectAsStateWithLifecycle()
    val currentChatModel by vm.currentChatModel.collectAsStateWithLifecycle()
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val errors by vm.errors.collectAsStateWithLifecycle()
    val permission by vm.acpPermission.collectAsStateWithLifecycle()
    permission?.let { request ->
        AcpPermissionDialog(request, vm::decideAcp) { vm.stopPermission(request) }
    }

    val imMode = navController.isImMode
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val softwareKeyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    // IM 模式不显示抽屉：从打开的抽屉进设置再开启 IM 模式时，恢复出的抽屉状态仍是打开的，不能拦截返回
    BackHandler(enabled = !imMode && drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }
    LaunchedEffect(drawerState.targetValue) {
        if (drawerState.targetValue == DrawerValue.Open) {
            focusManager.clearFocus(force = true)
            softwareKeyboardController?.hide()
        }
    }

    val windowAdaptiveInfo = LocalWindowInfo.current.containerDpSize
    val isBigScreen = windowAdaptiveInfo.width > windowAdaptiveInfo.height && windowAdaptiveInfo.width >= 1100.dp
    LaunchedEffect(isBigScreen) {
        if (isBigScreen && drawerState.isOpen) drawerState.close()
    }

    val startVoiceMode = rememberVoiceModeStarter(vm, setting)
    val chatListState = rememberLazyListState()

    @Composable
    fun Content(bigScreen: Boolean, im: Boolean = false) {
        ChatPageContent(
            onStartVoiceMode = startVoiceMode,
            inputState = vm.inputState,
            execution = execution,
            processingStatus = processingStatus,
            setting = setting,
            conversation = conversation,
            drawerState = drawerState,
            navController = navController,
            vm = vm,
            chatListState = chatListState,
            initialNodeId = nodeId,
            assistant = assistant,
            currentChatModel = currentChatModel,
            bigScreen = bigScreen,
            imMode = im,
            errors = errors,
            onDismissError = vm::dismissError,
            onClearAllErrors = vm::clearAllErrors,
        )
    }

    when {
        imMode -> Content(bigScreen = isHomeTwoPane(), im = true)
        isBigScreen -> PermanentNavigationDrawer(
            drawerContent = {
                ChatDrawerContent(
                    navController = navController,
                    current = conversation,
                    settings = setting,
                )
            },
        ) { Content(bigScreen = true) }

        else -> ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ChatDrawerContent(
                    navController = navController,
                    current = conversation,
                    settings = setting,
                    onCloseDrawer = { scope.launch { drawerState.close() } },
                )
            },
        ) { Content(bigScreen = false) }
    }
}

@Composable
private fun ChatPageContent(
    onStartVoiceMode: () -> Unit,
    inputState: ChatInputState,
    execution: RunningExecution?,
    processingStatus: String? = null,
    setting: Settings,
    bigScreen: Boolean,
    imMode: Boolean = false,
    conversation: Conversation,
    drawerState: DrawerState,
    navController: Navigator,
    vm: ChatVM,
    chatListState: LazyListState,
    initialNodeId: Uuid?,
    assistant: Assistant,
    currentChatModel: Model?,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    val sessionActivity = execution?.activity

    var previewMode by rememberSaveable { mutableStateOf(false) }
    val collaboration by vm.collaborationView.collectAsStateWithLifecycle(initialValue = CollaborationSnapshot())
    var showCollaboration by rememberSaveable(conversation.id) { mutableStateOf(false) }
    var showDiagnosticTargetDialog by remember { mutableStateOf(false) }
    val debugLeases by vm.debugLeases.collectAsStateWithLifecycle(initialValue = emptyMap())
    val selectionState = remember(conversation.id) { ChatSelectionState() }
    val directory = directoryViewModel()
    var showDeleteConfirm by remember(conversation.id) { mutableStateOf(false) }
    val hazeState = rememberHazeState()
    var showUsage by remember { mutableStateOf(false) }
    if (showUsage) {
        ConversationUsageDialog(conversation, setting, currentChatModel?.inputCapacity()?.window) { showUsage = false }
    }
    var showControlSheet by remember { mutableStateOf(false) }
    var showContextPolicy by remember(conversation.id) { mutableStateOf(false) }
    val attachmentPickerActions = rememberChatAttachmentPickerActions(
        inputState = inputState,
        setting = setting,
        onAttachmentAdded = { showControlSheet = false },
    )

    val completionProviders = remember(assistant.workspaceId, conversation.workspaceCwd, workspaceRepository) {
        assistant.workspaceId?.let { workspaceId ->
            listOf(
                WorkspaceCompletionProvider(
                    workspaceId = workspaceId.toString(),
                    repository = workspaceRepository,
                    currentCwd = conversation.workspaceCwd,
                )
            )
        }.orEmpty()
    }

    val previewListState = rememberLazyListState()
    val chatScrollAnchor = remember(conversation.id, setting.displaySetting.chatScrollMode) {
        ChatScrollAnchorState(followReply = setting.displaySetting.chatScrollMode == ChatScrollMode.FOLLOW_REPLY)
    }
    val listScrolledUnderTopBar by remember(chatListState, previewListState) {
        derivedStateOf {
            if (previewMode) previewListState.canScrollBackward else chatListState.canScrollBackward
        }
    }

    TTSAutoPlay(vm = vm, setting = setting, conversation = conversation)
    BackHandler(previewMode) { previewMode = false }

    fun submitInput(mode: ChatSubmitMode) {
        val decision = ChatSendController.decide(
            mode = mode,
            contents = inputState.getContents(),
            editingMessageId = inputState.editingMessage,
            loading = execution != null,
            chatModel = setting.localTarget(conversation)?.model,
            acp = conversation.config?.acp,
        )
        when (decision) {
            ChatSendDecision.CancelGeneration -> execution?.let { vm.stopGeneration(it.id) }
            is ChatSendDecision.EditMessage -> {
                vm.handleMessageEdit(parts = decision.parts, messageId = decision.messageId)
            }

            is ChatSendDecision.SendMessage -> {
                chatScrollAnchor.anchorNextUserMessage(conversation.messageNodes)
                vm.handleMessageSend(decision.action())
            }

            is ChatSendDecision.Rejected -> when (decision.reason) {
                ChatSendRejection.EMPTY_INPUT -> Unit
                ChatSendRejection.INVALID_SEARCH_INPUT -> toaster.show(context.getString(R.string.search_invalid_input), type = ToastType.Error)
                ChatSendRejection.MISSING_MODEL ->
                    toaster.show(conversation.config?.localProblem ?: context.getString(R.string.chat_send_select_model_first), type = ToastType.Error)
                ChatSendRejection.ACP_NON_TEXT_UNSUPPORTED ->
                    toaster.show(context.getString(R.string.chat_send_acp_text_only), type = ToastType.Error)
                ChatSendRejection.ACP_NEEDS_RESET ->
                    toaster.show(context.getString(R.string.chat_send_acp_needs_reset), type = ToastType.Error)
            }
        }
    }

    ContextHost(conversation, execution != null, vm::manageContext, vm::reviseCheckpoint, vm::editAgreement) {
        Surface(
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier.fillMaxSize(),
        ) {
            AssistantBackground(assistant = assistant, modifier = Modifier.hazeSource(hazeState))
            val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
            Scaffold(
                topBar = {
                    ChatTopBar(
                        settings = setting,
                        assistant = assistant,
                        chatModel = currentChatModel,
                        conversation = conversation,
                        bigScreen = bigScreen,
                        drawerState = drawerState,
                        onBack = if (imMode && !bigScreen) navController::popBackStack else null,
                        hazeState = hazeState,
                        showCapsuleBackground = listScrolledUnderTopBar,
                        onNewChat = { navController.newDirectoryChat(directory.browser.filter.value) },
                        onShowOverview = {
                            selectionState.selecting = false
                            previewMode = true
                        },
                        onExport = {
                            previewMode = false
                            selectionState.startAll()
                        },
                        onDelete = { showDeleteConfirm = true },
                        continuousActive = debugLeases.isNotEmpty(),
                        onCollaboration = { showCollaboration = true },
                        collaborationLabel = when {
                            collaboration.work.any { it.phase == WorkPhase.APPROVAL } -> stringResource(R.string.collaboration_approval)
                            collaboration.work.any { it.phase == WorkPhase.WAITING } -> stringResource(R.string.collaboration_waiting)
                            collaboration.work.any { it.phase == WorkPhase.WORKING } -> stringResource(R.string.collaboration_working)
                            collaboration.active -> stringResource(R.string.collaboration_active)
                            else -> null
                        },
                        onSelectDiagnosticTarget = { showDiagnosticTargetDialog = true },
                        onUpdateTitle = vm::updateTitle,
                    )
                },
                bottomBar = {
                    val messageQueue by vm.messageQueue.collectAsStateWithLifecycle()
                    val backgroundTasks by vm.backgroundTasks.collectAsStateWithLifecycle()
                    var showBackgroundTasks by remember { mutableStateOf(false) }
                    if (showBackgroundTasks) {
                        BackgroundTasksSheet(
                            tasks = backgroundTasks,
                            onStop = vm::stopBackgroundTask,
                            onDismiss = { showBackgroundTasks = false },
                        )
                    }
                    val acpStatusLabel = conversation.config?.acp?.let {
                        stringResource(
                            if (execution == null && it.needsReset) R.string.chat_acp_status_needs_reset
                            else R.string.chat_acp_status_active,
                        )
                    }
                    val nextRequest by vm.nextRequest.collectAsStateWithLifecycle()
                    ChatInput(
                        reasoning = nextRequest?.first,
                        search = nextRequest?.second,
                        onSearchOnly = { submitInput(ChatSubmitMode.SEARCH_ONLY) },
                        contextPolicy = conversation.contextState.policy,
                        onUsage = { showUsage = true },
                        onUpdateContextPolicy = vm::updateContextPolicy,
                        onStartVoiceMode = onStartVoiceMode,
                        voiceState = voiceState,
                        onStopVoiceMode = vm.voiceSession::stop,
                        state = inputState,
                        supplementPanel = { SupplementPanel(conversation, vm, inputState) },
                        messageQueue = messageQueue,
                        onRemoveQueuedMessage = vm::removeQueuedMessage,
                        onBeginEditQueuedMessage = vm::beginEditQueuedMessage,
                        onFinishEditQueuedMessage = vm::confirmQueueEdit,
                        onCancelEditQueuedMessage = vm::cancelQueueEdit,
                        onResumeMessageQueue = vm::resumeMessageQueue,
                        runningBackgroundTasks = backgroundTasks.count { it.status == BackgroundShellStatus.RUNNING },
                        onShowBackgroundTasks = { showBackgroundTasks = true },
                        acpLabel = acpStatusLabel,
                        workspaceHostAccess = conversation.workspaceHostAccess,
                        onDisableWorkspaceHostAccess = { vm.disableHost() },
                        loading = execution != null,
                        settings = setting,
                        assistant = assistant,
                        chatModel = currentChatModel,
                        hazeState = hazeState,
                        completionProviders = completionProviders,
                        onSendClick = { submitInput(ChatSubmitMode.SEND) },
                        onLongSendClick = { submitInput(ChatSubmitMode.APPEND_ONLY) },
                        onUpdateChatModel = vm::setChatModel,
                        onChoice = vm::choose,
                        onMoreClick = { showControlSheet = true },
                    )
                },
                containerColor = Color.Transparent,
            ) { innerPadding ->
                val display by vm.display.collectAsStateWithLifecycle(initialValue = ConversationDisplay(conversation, null))
                ChatList(
                    innerPadding = innerPadding,
                    display = display,
                    initialNodeId = initialNodeId,
                    initialized = vm.chatListInitialized,
                    onInitialized = { vm.chatListInitialized = true },
                    state = chatListState,
                    previewListState = previewListState,
                    selectionState = selectionState,
                    scrollAnchor = chatScrollAnchor,
                    loading = execution != null,
                    compressing = sessionActivity == SessionActivity.Compressing,
                    processingStatus = processingStatus,
                    previewMode = previewMode,
                    onPreviewModeChange = { previewMode = it },
                    settings = setting,
                    hazeState = hazeState,
                    errors = errors,
                    onDismissError = onDismissError,
                    onClearAllErrors = onClearAllErrors,
                    onContinue = vm::continueFromBreakpoint,
                    onRegenerate = { msg, scope ->
                        chatScrollAnchor.anchorTurnOf(conversation.messageNodes, msg.id)
                        vm.regenerateAtMessage(msg, scope)
                    },
                    onEdit = { msg, version, readOnly ->
                        inputState.editingVersion = version
                        inputState.editingMessage = msg.id
                        inputState.setContents(msg.parts.filterIndexed { index, _ -> index !in readOnly })
                    },
                    onForkMessage = { msg, prefix ->
                        scope.launch {
                            vm.forkMessage(message = msg, expectedPrefix = prefix)?.let { fork ->
                                navigateToChatPage(navController, chatId = fork.id)
                            }
                        }
                    },
                    onDelete = { id, scope ->
                        if (execution != null) vm.showDeleteBlockedWhileGeneratingError()
                        else vm.deleteMessage(id, scope)
                    },
                    onUpdateMessage = { newNode, version ->
                        vm.selectMessageNode(newNode.id, newNode.selectIndex, version)
                    },
                    onRestoreAttachment = { id, index, version -> vm.restoreAttachment(id, index, version) },
                    onSetGoogleThoughtSignaturesIgnored = vm::setGoogleThoughtSignaturesIgnored,
                    onClickSuggestion = { suggestion ->
                        inputState.exitEditing()
                        inputState.setMessageText(suggestion)
                    },
                    onTranslate = vm::translateMessage,
                    onClearTranslation = { message -> vm.clearTranslationField(message.id) },
                    onToolApproval = vm::handleToolApproval,
                    subagentControls = vm.subagentControls,
                    onToolAnswer = vm::handleToolAnswer,
                    onDebugSendApproval = vm::handleDebugSendApproval,
                    onDebugSendCardShown = vm::handleDebugSendCardShown,
                    onToggleFavorite = vm::toggleMessageFavorite,
                    onConversationSystemPromptChange = vm::updateConversationSystemPrompt,
                    onSupplementalPromptChange = vm::updateSupplementalPrompt,
                )
            }

            RikkaConfirmDialog(
                show = showDeleteConfirm,
                title = stringResource(R.string.confirm_delete),
                confirmText = stringResource(R.string.delete),
                dismissText = stringResource(R.string.cancel),
                onConfirm = {
                    showDeleteConfirm = false
                    scope.launch {
                        vm.deleteConversation(conversation).join()
                        if (imMode) navController.popBackStack()
                        else navController.newDirectoryChat(directory.browser.filter.value)
                    }
                },
                onDismiss = { showDeleteConfirm = false },
                text = { Text(stringResource(R.string.chat_page_delete_conversation_confirm)) },
            )

            if (showContextPolicy) {
                ContextPolicyPicker(
                    config = conversation.contextState.policy,
                    onDismissRequest = { showContextPolicy = false },
                    onUpdateConfig = vm::updateContextPolicy,
                )
            }

            if (showControlSheet) {
                val inbox by vm.messageQueue.collectAsStateWithLifecycle()
                ChatControlSheet(
                    conversation = conversation,
                    assistant = assistant,
                    chatModel = currentChatModel,
                    busy = execution != null || inbox.items.isNotEmpty() || conversation.isAwaitingToolApproval,
                    mcpManager = vm.mcpManager,
                    attachmentPickerActions = attachmentPickerActions,
                    onStartVoiceMode = if (
                        setting.getSelectedASRProvider()?.supportsServerVadVoiceMode == true &&
                        voiceState.phase == VoicePhase.Off
                    ) {
                        {
                            showControlSheet = false
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            onStartVoiceMode()
                        }
                    } else null,
                    onOpenContextPolicy = {
                        showControlSheet = false
                        showContextPolicy = true
                    },
                    execution = execution,
                    historyEstimate = vm::historyEstimate,
                    previewMaintenance = vm::previewMaintenance,
                    onMaintain = vm::maintain,
                    onChoice = vm::choose,
                    onUpdateWorkspaceCwd = vm::updateWorkspaceCwd,
                    onPreset = vm::preset,
                    queryOptions = vm::options,
                    onConfigureAcp = vm::configureAcp,
                    onUpdateSearchMode = { mode ->
                        vm.updateSearch(
                            enableWebSearch = mode == SearchMode.EXTERNAL,
                            builtInSearch = mode == SearchMode.BUILT_IN,
                        )
                    },
                    onDismiss = { showControlSheet = false },
                )
            }

            if (showCollaboration) {
                SessionCollaborationSheet(vm, conversation, collaboration, execution?.id,
                    onDismiss = { showCollaboration = false },
                    onOpen = { peer ->
                        showCollaboration = false
                        navigateToChatPage(navController, chatId = peer.id, nodeId = peer.node)
                    },
                )
            }
            if (showDiagnosticTargetDialog) {
                DiagnosticTargetSheet(vm, setting, onDismiss = { showDiagnosticTargetDialog = false })
            }
        }
    }
}

@Composable
private fun ConversationUsageDialog(chat: Conversation, settings: Settings, limit: Int?, dismiss: () -> Unit) {
    val meter: RequestMeter = koinInject()
    val stats = androidx.compose.runtime.produceState<me.rerere.rikkahub.data.ai.context.ConversationUsage?>(
        null, chat, settings, limit, meter,
    ) { value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { chat.displayUsage(settings, limit, meter) } }.value
    fun describe(usage: me.rerere.ai.core.TokenUsage?): String {
        if (usage == null) return "未上报"
        val d = usage.details
        val hit = usage.cacheHitRate?.let { "%.1f%%".format(it * 100) } ?: "—"
        val input = usage.promptTokens.takeIf { it > 0 || d?.input == 0 }
        val output = usage.completionTokens.takeIf { it > 0 || d?.output == 0 }
        return (if (usage.partial) "仅已上报部分 · " else "") +
            "输入 ${input ?: "—"} · 输出（含思考） ${output ?: "—"}\n" +
            "未缓存 ${d?.uncached ?: "—"} · 缓存读 ${d?.cacheRead ?: "—"} / 写 ${d?.cacheWrite ?: "—"}\n" +
            "思考 ${d?.thinking ?: "—"} · 命中率 $hit"
    }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = dismiss,
        title = { androidx.compose.material3.Text("Token 用量") },
        text = { androidx.compose.material3.Text(stats?.let {
            "下次输入粗估 ${it.estimatedNext} · 规划窗口 ${it.limit ?: "—"}\n" +
                "会话严格输入上限 ${chat.contextState.policy.strictInputTokens ?: "未设置"}\n\n" +
                "最后请求 · ${it.lastSource ?: "来源未知"}\n${describe(it.lastRequest)}\n\n" +
                "本轮\n${describe(it.turn)}\n\n当前分支累计\n${describe(it.branch)}"
        } ?: "…", modifier = Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { androidx.compose.material3.TextButton(onClick = dismiss) { androidx.compose.material3.Text("关闭") } },
    )
}
