package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.service.Choice
import me.rerere.rikkahub.service.PresetPreview
import me.rerere.rikkahub.service.ConversationAction
import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.analytics.FirebaseAnalytics
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import me.rerere.rikkahub.ui.components.message.SubagentControls
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.availableOn
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.rikkahub.service.BackgroundShellTask
import me.rerere.rikkahub.service.ChatDraftManager
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.DebugCardDecision
import me.rerere.rikkahub.service.DebugGrantOptions
import me.rerere.rikkahub.service.DebugGrantTarget
import me.rerere.rikkahub.service.ChatControls
import me.rerere.rikkahub.service.CollaborationProposal
import me.rerere.rikkahub.service.ReceiptQuery
import me.rerere.rikkahub.service.chatTools
import me.rerere.rikkahub.service.searchPlan
import me.rerere.rikkahub.service.nextReasoning
import me.rerere.rikkahub.data.ai.localResources
import me.rerere.rikkahub.service.acp.AcpPermission
import me.rerere.rikkahub.service.DraftKey
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.hooks.writeStringPreference
import me.rerere.rikkahub.utils.base64Decode
import me.rerere.rikkahub.web.ApiException
import me.rerere.rikkahub.data.ai.context.ContextCommand
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import kotlin.uuid.Uuid

private const val TAG = "ChatVM"

// [FORK-MERGE-POLICY: DRAFTS] One conversation key through first send; preserve ActiveOwner handoff.
data class ChatVMArgs(
    val id: String,
    val assistantId: String? = null,
    val projectId: String? = null,
    val initText: String? = null,
    val initFiles: List<Uri> = emptyList(),
)

class ChatVM internal constructor(
    args: ChatVMArgs,
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val chatService: ChatControls,
    private val chatDraftManager: ChatDraftManager,
    private val analytics: FirebaseAnalytics,
    private val filesManager: FilesManager,
    val mcpManager: me.rerere.rikkahub.data.ai.mcp.McpManager,
    private val backgroundShellManager: BackgroundShellManager,
) : ViewModel() {
    private val _conversationId: Uuid = Uuid.parse(args.id)
    private val assistantId = args.assistantId?.let(Uuid::parse)
    private val projectId = args.projectId?.let(Uuid::parse)
    private val initText: String? = args.initText
    private val initFiles: List<Uri> = args.initFiles
    private val draftOwnerId: Uuid = Uuid.random()
    private val draftKey = DraftKey.Conversation(_conversationId)
    private var draftInitialized: Boolean = false
    private var conversationDeleted: Boolean = false
    val conversation: StateFlow<Conversation> = chatService.observeCommitted(_conversationId)
    internal val display = chatService.observeDisplay(_conversationId)
    internal val subagentControls = SubagentControls(
        observe = { parent, index -> chatService.observeSubagentTask(_conversationId, parent, index) },
        stop = { parent, run -> chatService.stopSubagent(_conversationId, parent, run) },
        preview = { selection -> chatService.previewSubagentSource(_conversationId, selection) },
    )
    internal val acpPermission = chatService.observeAcpPermission(_conversationId)

    internal fun decideAcp(request: AcpPermission, option: AcpPermission.Option) {
        chatService.selectAcpPermission(_conversationId, request, option)
    }

    internal fun configureAcp(enable: Boolean, workspaceId: Uuid?) {
        viewModelScope.launch {
            try {
                chatService.configureAcp(_conversationId, enable, workspaceId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                chatService.addError(e, _conversationId, title = "ACP")
            }
        }
    }
    var chatListInitialized by mutableStateOf(false) // 聊天列表是否已经滚动到底部

    // 聊天输入状态 - 保存在 ViewModel 中避免 TransactionTooLargeException
    val inputState = ChatInputState()

    val voiceSession = VoiceSessionController(viewModelScope, context::getString) {
        chatService.enqueueVoiceMessage(_conversationId, it)
    }

    val execution = chatService.observeExecution(_conversationId)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val processingStatus: StateFlow<String?> =
        chatService
            .getProcessingStatusFlow(_conversationId)

    internal val liveSupplementStep = chatService.getLiveSupplementStepFlow(_conversationId)

    init {
        // 添加对话引用
        chatService.addConversationReference(_conversationId)

        // [FORK-MERGE-POLICY: DRAFTS] Keep ChatDraftManager init flow; forward assistantId to initializeConversation.
        // 初始化对话并恢复输入草稿
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                chatDraftManager.ensureLoaded()
            }
            chatService.initializeConversation(_conversationId, assistantId, projectId)
            if (conversationDeleted || !chatService.canAttachDraft(_conversationId)) return@launch


            val decodedInitText = initText?.base64Decode()?.takeIf { it.isNotEmpty() }
            val hasExternalInit = decodedInitText != null || initFiles.isNotEmpty()

            if (hasExternalInit) {
                val initParts = if (initFiles.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        initFiles.mapNotNull { sourceUri ->
                            val type = filesManager.getFileMimeType(sourceUri)
                            val localFile = filesManager.createChatFilesByContents(listOf(sourceUri)).firstOrNull()
                                ?: return@mapNotNull null
                            when {
                                type?.startsWith("image/") == true -> UIMessagePart.Image(url = localFile.toString())
                                type?.startsWith("video/") == true -> UIMessagePart.Video(url = localFile.toString())
                                type?.startsWith("audio/") == true -> UIMessagePart.Audio(url = localFile.toString())
                                else -> null
                            }
                        }
                    }
                } else {
                    emptyList()
                }
                if (initParts.isNotEmpty()) {
                    inputState.messageContent = initParts
                }
                if (decodedInitText != null) {
                    inputState.setMessageText(decodedInitText)
                }
                val installed = chatDraftManager.bindOwner(
                    key = draftKey,
                    ownerId = draftOwnerId,
                    initialDraft = inputState.toDraft(),
                    snapshotProvider = inputState::toDraft,
                    onDiscarded = ::onDraftDiscardedExternally,
                )
                if (!installed) {
                    onDraftDiscardedExternally()
                    if (initParts.isNotEmpty()) filesManager.deleteChatFiles(initParts.localFileUrls().map { it.toUri() })
                    return@launch
                }
            } else {
                val restored = chatDraftManager.attachAndRestore(
                    key = draftKey,
                    ownerId = draftOwnerId,
                    snapshotProvider = inputState::toDraft,
                    onDiscarded = ::onDraftDiscardedExternally,
                )
                if (!chatService.canAttachDraft(_conversationId)) return@launch
                if (restored != null && inputState.isEmpty() && !inputState.isEditing()) {
                    inputState.restoreDraft(
                        draft = restored,
                        canRestoreEditing = { messageId ->
                            conversation.value.getMessageNodeByMessageId(messageId) != null
                        },
                    )
                } else if (!inputState.isEmpty() || inputState.isEditing()) {
                    chatDraftManager.update(draftKey, draftOwnerId, inputState.toDraft())
                }
            }

            draftInitialized = true
            observeInputDraftChanges()
        }

        // 记住对话ID, 方便下次启动恢复
        context.writeStringPreference("lastConversationId", _conversationId.toString())
    }

    override fun onCleared() {
        if (!conversationDeleted && draftInitialized) {
            val final = inputState.toDraft()
            if (final.isPersistable) chatService.retainDraft(_conversationId)
            chatDraftManager.detach(draftKey, draftOwnerId, final)
        }
        voiceSession.stop()
        super.onCleared()
        // 移除对话引用
        chatService.removeConversationReference(_conversationId)
    }

    private suspend fun observeInputDraftChanges() {
        snapshotFlow { inputState.toDraft() }
            .distinctUntilChanged { old, new -> old.hasSameContent(new) }
            .collect { draft ->
                if (conversationDeleted || !draftInitialized) return@collect
                chatDraftManager.update(draftKey, draftOwnerId, draft)
                if (draft.isPersistable) chatService.retainDraft(_conversationId)
            }
    }

    private fun onEditSubmitted() {
        chatDraftManager.clearOnSend(draftKey, draftOwnerId)
    }

    private fun onDraftDiscardedExternally() {
        viewModelScope.launch {
            conversationDeleted = true
            inputState.clearInput()
        }
    }

    // 用户设置
    val settings: StateFlow<Settings> =
        settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    // 流式输出时会话每个 chunk 都在变，助手和模型只取决于下面这几个字段
    private val configuredConversation = conversation.distinctUntilChanged { old, new ->
        old.assistantId == new.assistantId && old.config == new.config
    }

    // 仅供旧控件显示；草稿和历史会话均从会话快照读取。
    val assistant: StateFlow<Assistant> = combine(settings, configuredConversation) { settings, conversation ->
        settings.getAssistantOf(conversation)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, settings.value.getAssistantOf(conversation.value))

    internal val nextRequest = combine(settings, configuredConversation) { settings, chat ->
        val config = chat.config ?: return@combine null
        val resources = settings.localResources(chat, includeLegacyMemory = false)
        chat.nextReasoning(resources) to config.chatTools(resources).searchPlan()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, 0), null)

    // 当前模型
    val currentChatModel: StateFlow<Model?> = combine(settings, configuredConversation) { settings, conversation ->
        if (conversation.config == null) return@combine null
        settings.getChatModelOf(conversation)?.takeIf { model ->
            model.findProvider(settings.providers, checkOverwrite = false)?.let(model::availableOn) == true
        }
    }.stateIn(viewModelScope, SharingStarted.Lazily, null)

    // 错误状态
    val errors: StateFlow<List<ChatError>> = chatService.errors

    fun dismissError(id: Uuid) = chatService.dismissError(id)

    fun clearAllErrors() = chatService.clearAllErrors()

    val messageQueue = chatService.getInboxFlow(_conversationId)

    fun removeQueuedMessage(id: Uuid) {
        queueCommand(ConversationAction.RemoveQueued(id)) {}
    }

    fun beginEditQueuedMessage(id: Uuid) = chatService.beginEditQueuedMessage(_conversationId, id)
    fun cancelQueueEdit(id: Uuid) = chatService.cancelQueueEdit(_conversationId, id)

    fun confirmQueueEdit(id: Uuid, parts: List<UIMessagePart>, done: (Boolean) -> Unit) {
        queueCommand(ConversationAction.EditQueued(id, parts), done)
    }

    private fun queueCommand(action: ConversationAction, done: (Boolean) -> Unit) {
        viewModelScope.launch {
            try {
                chatService.perform(_conversationId, action)
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (action is ConversationAction.EditQueued) cancelQueueEdit(action.itemId)
                throw e
            } catch (e: Exception) {
                chatService.addError(e, _conversationId, title = "未保存排队输入")
                done(false)
                return@launch
            }
            done(true)
        }
    }

    fun resumeMessageQueue() = chatService.submit(_conversationId, ConversationAction.ResumeQueue)

    // 这个会话启动的后台命令，按启动时间排序
    val backgroundTasks: StateFlow<List<BackgroundShellTask>> = backgroundShellManager.tasks
        .map { tasks -> tasks.values.filter { it.conversationId == _conversationId }.sortedBy { it.startedAt } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    suspend fun stopBackgroundTask(id: String) = backgroundShellManager.stop(id)

    // 生成完成
    val generationDoneFlow: SharedFlow<Uuid> = chatService.generationDoneFlow

    suspend fun options() = checkNotNull(chatService.perform(_conversationId, ConversationAction.Options).options)

    fun choose(choice: Choice) = preset(choice) {}

    fun preset(action: ConversationAction, result: (PresetPreview?) -> Unit) {
        viewModelScope.launch {
            try {
                result(chatService.perform(_conversationId, action).preset)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                chatService.addError(e, _conversationId, title = "会话配置")
            }
        }
    }

    // 设置聊天模型
    fun setChatModel(model: Model) {
        choose(ConversationAction.Configure(modelId = model.id))
    }

    // 切换搜索方式
    fun updateSearch(enableWebSearch: Boolean, builtInSearch: Boolean) {
        choose(ConversationAction.Search(enableWebSearch, builtInSearch))
    }

    internal fun supplement(action: ConversationAction.Supplement, result: (Boolean) -> Unit) {
        viewModelScope.launch {
            try {
                chatService.perform(_conversationId, action)
                result(true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                result(false)
                chatService.addError(error, _conversationId, title = "补充未提交")
            }
        }
    }

    private var sending = false
    internal fun handleMessageSend(action: ConversationAction.Send) {
        if (sending || action.parts.isEmptyInputMessage()) return
        val original = inputState.getContents()
        sending = true
        queueCommand(action) { saved ->
            sending = false
            if (saved) {
                analytics.logEvent("ai_send_message", null)
                if (!inputState.isEditing() && inputState.getContents() == original) {
                    chatDraftManager.clearOnSend(draftKey, draftOwnerId)
                    inputState.clearInput()
                }
            }
        }
    }

    fun handleMessageEdit(parts: List<UIMessagePart>, messageId: Uuid) {
        if (parts.isEmptyInputMessage()) return
        val version = inputState.editingVersion
        analytics.logEvent("ai_edit_message", null)

        viewModelScope.launch {
            try {
                chatService.perform(_conversationId, ConversationAction.Edit(messageId, parts, version = version))
                if (inputState.editingMessage == messageId && inputState.getContents() == parts) {
                    onEditSubmitted()
                    inputState.clearInput()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                chatService.addError(error, _conversationId, title = "消息未修改")
            }
        }
    }

    internal suspend fun historyEstimate() = chatService.historyEstimate(_conversationId)

    suspend fun previewMaintenance(options: MaintenanceOptions) =
        checkNotNull(chatService.perform(_conversationId, ConversationAction.PreviewMaintenance(options)).maintenance)

    fun maintain(action: ConversationAction.Maintain) {
        val id = _conversationId
        viewModelScope.launch {
            try {
                chatService.perform(id, action)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                chatService.addError(error, id, title = context.getString(R.string.chat_control_section_context))
            }
        }
    }

    fun restoreAttachment(messageId: Uuid, partIndex: Int, version: String?) {
        viewModelScope.launch {
            runCatching {
                chatService.perform(_conversationId, ConversationAction.RestoreAttachment(messageId, partIndex, version))
            }.onFailure {
                chatService.addError(it, title = context.getString(R.string.error_title_compact_attachments))
            }
        }
    }

    fun setGoogleThoughtSignaturesIgnored(messageId: Uuid, ignored: Boolean) {
        viewModelScope.launch {
            runCatching {
                chatService.perform(_conversationId, ConversationAction.IgnoreSignatures(messageId, ignored))
            }.onFailure {
                chatService.addError(it, title = context.getString(R.string.error_title_operation))
            }
        }
    }

    suspend fun forkMessage(message: UIMessage, expectedPrefix: String?): Conversation? {
        return try {
            chatService.perform(_conversationId, ConversationAction.Fork(message.id, expectedPrefix ?: return null)).fork
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            chatService.addError(error, _conversationId, title = context.getString(R.string.error_title_operation))
            null
        }
    }

    fun deleteMessage(messageId: Uuid, expectedScope: String) {
        viewModelScope.launch {
            try {
                chatService.perform(_conversationId, ConversationAction.Delete(messageId, expectedScope))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                chatService.addError(error, _conversationId, title = context.getString(R.string.error_title_operation))
            }
        }
    }

    fun showDeleteBlockedWhileGeneratingError() {
        chatService.addError(
            error = IllegalStateException("请先停止生成再删除消息"),
            conversationId = _conversationId,
            title = context.getString(R.string.error_title_operation)
        )
    }

    fun continueFromBreakpoint(id: Uuid) = chatService.submit(_conversationId, ConversationAction.Continue(id))

    fun regenerateAtMessage(message: UIMessage, expectedScope: String?) {
        analytics.logEvent("ai_regenerate_at_message", null)
        chatService.submit(_conversationId, ConversationAction.Regenerate(message.id, expectedScope ?: return))
    }

    fun handleToolApproval(
        toolCallId: String,
        approved: Boolean,
        reason: String = ""
    ) {
        analytics.logEvent("ai_tool_approval", null)
        chatService.handleToolApproval(_conversationId, toolCallId, approved, reason)
    }

    fun handleToolAnswer(
        toolCallId: String,
        answer: String,
    ) {
        analytics.logEvent("ai_tool_answer", null)
        chatService.handleToolApproval(_conversationId, toolCallId, approved = true, answer = answer)
    }

    internal val collaboration = chatService.collaboration
    internal val collaborationView = collaboration.observe(_conversationId)
    internal val collaborationDirectory = chatService.collaborationDirectory()
    internal suspend fun saveEmptyConversation() {
        chatService.perform(_conversationId, ConversationAction.RetainDraft)
    }
    internal suspend fun prepareCollaboration(targets: Map<String, Uuid>, goal: String, limit: Int, wakes: Int) =
        withContext(Dispatchers.Default) { collaboration.prepare(_conversationId, targets, goal, limit, wakes) }
    internal suspend fun confirmCollaboration(proposal: CollaborationProposal) = withContext(Dispatchers.Default) {
        check(proposal.source.id == _conversationId)
        collaboration.confirm(proposal)
    }
    internal suspend fun collaborationReceipts(query: ReceiptQuery) = withContext(Dispatchers.Default) {
        val calls = query.outgoing.mapTo(mutableSetOf()) { it.call }
        val orders = if (calls.isEmpty()) emptyList() else chatService.assignmentReceipts(calls)
        val reports = if (query.incoming.isEmpty()) emptyList() else chatService.reportReceipts(query.incoming)
        query.resolve(orders, reports)
    }
    internal suspend fun collaborationPeer(id: Uuid, candidate: Uuid?) = chatService.collaborationPeer(id, candidate)

    internal val debugLeases = chatService.observeDebugLeases(_conversationId)

    internal suspend fun prepareDebugGrant(id: Uuid) = chatService.prepareDebugGrant(_conversationId, id)

    internal suspend fun startContinuous(target: DebugGrantTarget, options: DebugGrantOptions) =
        chatService.startContinuous(_conversationId, target, options)

    internal fun stopContinuous(target: Uuid) = chatService.stopContinuous(_conversationId, target)

    fun handleDebugSendApproval(decision: DebugCardDecision) {
        chatService.handleDebugSendApproval(_conversationId, decision)
    }

    fun handleDebugSendCardShown(toolCallId: String) {
        chatService.handleDebugSendCardShown(_conversationId, toolCallId)
    }

    suspend fun loadDiagnosticCandidates() = chatService.diagnosticCandidates(_conversationId)

    fun diagnosticTargets() = chatService.diagnosticTargets(_conversationId).associate { it.conversationId to it.shortId }

    suspend fun authorizeDiagnostic(targetId: Uuid) = chatService.authorizeDiagnostics(_conversationId, targetId) != null

    fun revokeDiagnostic(targetId: Uuid) {
        chatService.revokeDiagnostics(_conversationId, targetId)
    }

    fun stopGeneration(executionId: Uuid) {
        viewModelScope.launch { chatService.stopExecution(_conversationId, executionId) }
    }

    internal fun stopPermission(request: AcpPermission) {
        viewModelScope.launch { chatService.stopPermission(_conversationId, request) }
    }

    fun updateTitle(title: String) {
        viewModelScope.launch {
            chatService.perform(_conversationId, ConversationAction.SetTitle(title))
        }
    }

    fun deleteConversation(conversation: Conversation): Job {
        return viewModelScope.launch {
            chatService.deleteConversation(conversation.id)
        }
    }

    fun translateMessage(message: UIMessage, targetLanguage: Locale) {
        chatService.translateMessage(_conversationId, message, targetLanguage)
    }

    fun clearTranslationField(messageId: Uuid) {
        viewModelScope.launch {
            chatService.clearTranslationField(_conversationId, messageId)
        }
    }

    fun selectMessageNode(nodeId: Uuid, selectIndex: Int, version: String?) {
        viewModelScope.launch {
            try {
                chatService.perform(_conversationId, ConversationAction.Select(nodeId, selectIndex, version))
            } catch (e: ApiException) {
                // 界面上的分支已经过时（比如刚被清理掉），切换不了就算了
                Log.w(TAG, "selectMessageNode: ${e.message}")
            }
        }
    }

    fun updateConversationSystemPrompt(systemPrompt: String?) = preset(ConversationAction.SetPrompt(systemPrompt)) {}

    fun updateSupplementalPrompt(prompt: String?) = preset(ConversationAction.SetSupplementalPrompt(prompt)) {}

    fun updateWorkspaceCwd(workspaceCwd: String?) {
        viewModelScope.launch {
            chatService.updateWorkspaceCwd(_conversationId, workspaceCwd)
        }
    }

    fun updateContextPolicy(action: ConversationAction.Policy) {
        val id = _conversationId
        viewModelScope.launch { chatService.perform(id, action) }
    }

    suspend fun manageContext(command: ContextCommand) = chatService.perform(_conversationId, ConversationAction.Context(command)).context!!

    suspend fun editAgreement(text: String, locked: Boolean, version: String) {
        chatService.perform(_conversationId, ConversationAction.Agreement(text, locked, version))
    }

    suspend fun reviseCheckpoint(checkpointId: Uuid, text: String?, version: String) {
        chatService.perform(_conversationId, ConversationAction.Revise(checkpointId, text, version))
    }

    fun disableHost() = choose(Choice.Shield(me.rerere.rikkahub.service.HostAccess.OFF, null))

    fun toggleMessageFavorite(node: MessageNode) {
        viewModelScope.launch {
            try {
                chatService.toggleNodeFavorite(_conversationId, node.id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                chatService.addError(e, _conversationId, title = context.getString(R.string.error_title_operation))
            }
        }
    }

}
