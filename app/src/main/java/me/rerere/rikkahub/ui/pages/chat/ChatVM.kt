package me.rerere.rikkahub.ui.pages.chat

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
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.NodeFavoriteTarget
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.service.BackgroundShellManager
import me.rerere.rikkahub.service.BackgroundShellTask
import me.rerere.rikkahub.service.ChatDraft
import me.rerere.rikkahub.service.ChatDraftManager
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.DebugCardDecision
import me.rerere.rikkahub.service.DebugGrantOptions
import me.rerere.rikkahub.service.DebugGrantTarget
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.acp.AcpPermission
import me.rerere.rikkahub.service.DraftKey
import me.rerere.rikkahub.service.SessionActivity
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.hooks.writeStringPreference
import me.rerere.rikkahub.utils.base64Decode
import me.rerere.rikkahub.web.ApiException
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.data.ai.context.ContextCommand
import kotlin.uuid.Uuid

private const val TAG = "ChatVM"

// [FORK-MERGE-POLICY: DRAFTS] Keep ChatVMArgs + ChatDraftManager (preserves DraftKey.NewChat per-assistant drafts
// and ActiveOwner transition handoff). Forward upstream route params (like assistantId) here; drop ChatDraftStore.
data class ChatVMArgs(
    val id: String,
    val assistantId: String? = null,
    val initText: String? = null,
    val initFiles: List<Uri> = emptyList(),
)

class ChatVM(
    args: ChatVMArgs,
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val chatService: ChatService,
    private val chatDraftManager: ChatDraftManager,
    private val analytics: FirebaseAnalytics,
    private val filesManager: FilesManager,
    private val favoriteRepository: FavoriteRepository,
    private val backgroundShellManager: BackgroundShellManager,
    private val conversationRepository: ConversationRepository,
) : ViewModel() {
    private val _conversationId: Uuid = Uuid.parse(args.id)
    // 会话还不存在时用这个助手新建，为空则用当前助手（兼容上游 IM 模式选助手新建会话）
    private val assistantId: String? = args.assistantId
    private val initText: String? = args.initText
    private val initFiles: List<Uri> = args.initFiles
    private val draftOwnerId: Uuid = Uuid.random()
    private var activeDraftKey: DraftKey? = null
    private var hasStartedConversation: Boolean = false
    private var draftInitialized: Boolean = false
    private var conversationDeleted: Boolean = false
    val conversation: StateFlow<Conversation> = chatService.observeCommitted(_conversationId)
    internal val display = chatService.observeDisplay(_conversationId)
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

    // 异步任务 (从ChatService获取，响应式)
    val conversationJob: StateFlow<Job?> =
        chatService
            .getGenerationJobStateFlow(_conversationId)
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val sessionActivity: StateFlow<SessionActivity?> =
        chatService
            .getActivityFlow(_conversationId)
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val processingStatus: StateFlow<String?> =
        chatService
            .getProcessingStatusFlow(_conversationId)

    val conversationJobs = chatService
        .getConversationJobs()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    init {
        // 添加对话引用
        chatService.addConversationReference(_conversationId)

        // [FORK-MERGE-POLICY: DRAFTS] Keep ChatDraftManager init flow; forward assistantId to initializeConversation.
        // 初始化对话并恢复输入草稿
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                chatDraftManager.ensureLoaded()
            }
            chatService.initializeConversation(_conversationId, assistantId?.let { Uuid.parse(it) })
            if (conversationDeleted) return@launch

            if (chatService.isConversationStarted(_conversationId)) {
                hasStartedConversation = true
            }
            val initialKey = resolveDraftKey()
            activeDraftKey = initialKey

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
                if (conversationDeleted) {
                    if (initParts.isNotEmpty()) {
                        filesManager.deleteChatFiles(initParts.localFileUrls().map { it.toUri() })
                    }
                    return@launch
                }
                if (initParts.isNotEmpty()) {
                    inputState.messageContent = initParts
                }
                if (decodedInitText != null) {
                    inputState.setMessageText(decodedInitText)
                }
                chatDraftManager.bindOwner(
                    key = initialKey,
                    ownerId = draftOwnerId,
                    initialDraft = inputState.toDraft(),
                    snapshotProvider = inputState::toDraft,
                    onDiscarded = ::onDraftDiscardedExternally,
                )
            } else {
                val restored = chatDraftManager.attachAndRestore(
                    key = initialKey,
                    ownerId = draftOwnerId,
                    snapshotProvider = inputState::toDraft,
                    onDiscarded = ::onDraftDiscardedExternally,
                )
                if (restored != null && inputState.isEmpty() && !inputState.isEditing()) {
                    inputState.restoreDraft(
                        draft = restored,
                        canRestoreEditing = { messageId ->
                            conversation.value.getMessageNodeByMessageId(messageId) != null
                        },
                    )
                } else if (!inputState.isEmpty() || inputState.isEditing()) {
                    chatDraftManager.update(initialKey, draftOwnerId, inputState.toDraft())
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
            val key = activeDraftKey ?: resolveDraftKey()
            chatDraftManager.detach(key, draftOwnerId, inputState.toDraft())
        }
        voiceSession.stop()
        super.onCleared()
        // 移除对话引用
        chatService.removeConversationReference(_conversationId)
    }

    private fun resolveDraftKey(): DraftKey {
        if (hasStartedConversation || chatService.isConversationStarted(_conversationId)) {
            hasStartedConversation = true
            return DraftKey.Conversation(_conversationId)
        }
        return DraftKey.NewChat(conversation.value.assistantId)
    }

    private suspend fun observeInputDraftChanges() {
        snapshotFlow { inputState.toDraft() }
            .distinctUntilChanged { old, new -> old.hasSameContent(new) }
            .collect { draft ->
                if (conversationDeleted || !draftInitialized) return@collect
                syncCurrentDraft(draft)
            }
    }

    private fun syncCurrentDraft(draft: ChatDraft) {
        val currentKey = resolveDraftKey()
        val previousKey = activeDraftKey
        if (previousKey != null && previousKey != currentKey) {
            chatDraftManager.transferDraftKey(
                fromKey = previousKey,
                toKey = currentKey,
                ownerId = draftOwnerId,
                currentDraft = draft,
                snapshotProvider = inputState::toDraft,
                onDiscarded = ::onDraftDiscardedExternally,
            )
            activeDraftKey = currentKey
            return
        }
        activeDraftKey = currentKey
        chatDraftManager.update(currentKey, draftOwnerId, draft)
    }

    private fun onMessageSubmitted() {
        hasStartedConversation = true
        val convKey = DraftKey.Conversation(_conversationId)
        val previousKey = activeDraftKey
        if (previousKey is DraftKey.NewChat) {
            chatDraftManager.promoteOnFirstSend(
                fromKey = previousKey,
                toKey = convKey,
                ownerId = draftOwnerId,
                snapshotProvider = inputState::toDraft,
                onDiscarded = ::onDraftDiscardedExternally,
            )
        } else {
            chatDraftManager.clearOnSend(convKey, draftOwnerId)
        }
        activeDraftKey = convKey
    }

    private fun onEditSubmitted() {
        val key = activeDraftKey ?: resolveDraftKey()
        chatDraftManager.clearOnSend(key, draftOwnerId)
    }

    private fun onDraftDiscardedExternally() {
        viewModelScope.launch {
            hasStartedConversation = false
            activeDraftKey = null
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

    // 会话视角下的助手：会话开始后，模型、思考级别、搜索等以会话上固定的配置为准
    val assistant: StateFlow<Assistant> = combine(settings, configuredConversation) { settings, conversation ->
        settings.getAssistantOf(conversation)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, settings.value.getAssistantOf(conversation.value))

    // 当前模型
    val currentChatModel: StateFlow<Model?> = combine(settings, configuredConversation) { settings, conversation ->
        settings.getChatModelOf(conversation)
    }.stateIn(viewModelScope, SharingStarted.Lazily, settings.value.getChatModelOf(conversation.value))

    // 错误状态
    val errors: StateFlow<List<ChatError>> = chatService.errors

    fun dismissError(id: Uuid) = chatService.dismissError(id)

    fun clearAllErrors() = chatService.clearAllErrors()

    val messageQueue = chatService.getInboxFlow(_conversationId)

    fun removeQueuedMessage(id: Uuid) = chatService.submit(_conversationId, ConversationAction.RemoveQueued(id))

    fun beginEditQueuedMessage(id: Uuid) = chatService.beginEditQueuedMessage(_conversationId, id)

    fun finishEditQueuedMessage(id: Uuid, parts: List<UIMessagePart>?) =
        if (parts == null) chatService.finishEditQueuedMessage(_conversationId, id)
        else chatService.submit(_conversationId, ConversationAction.EditQueued(id, parts))

    fun resumeMessageQueue() = chatService.submit(_conversationId, ConversationAction.ResumeQueue)

    // 这个会话启动的后台命令，按启动时间排序
    val backgroundTasks: StateFlow<List<BackgroundShellTask>> = backgroundShellManager.tasks
        .map { tasks -> tasks.values.filter { it.conversationId == _conversationId }.sortedBy { it.startedAt } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    suspend fun stopBackgroundTask(id: String) = backgroundShellManager.stop(id)

    // 生成完成
    val generationDoneFlow: SharedFlow<Uuid> = chatService.generationDoneFlow

    // MCP管理器
    val mcpManager = chatService.mcpManager

    // 更新设置
    fun updateSettings(fn: (Settings) -> Settings): Job {
        return viewModelScope.launch {
            var oldSettings: Settings? = null
            var newSettings: Settings? = null
            settingsStore.update { old ->
                fn(old).also { new ->
                    oldSettings = old
                    newSettings = new
                }
            }
            // 检查用户头像是否有变化，如果有则删除旧头像
            checkUserAvatarDelete(oldSettings ?: return@launch, newSettings ?: return@launch)
        }
    }

    // 检查用户头像删除
    private fun checkUserAvatarDelete(oldSettings: Settings, newSettings: Settings) {
        val oldAvatar = oldSettings.displaySetting.userAvatar
        val newAvatar = newSettings.displaySetting.userAvatar

        if (oldAvatar is Avatar.Image && oldAvatar != newAvatar) {
            filesManager.deleteChatFiles(listOf(oldAvatar.url.toUri()))
        }
    }

    // 聊天页对助手的修改：新会话直接改助手，会话开始后只改当前会话
    fun updateAssistant(assistant: Assistant) {
        viewModelScope.launch {
            chatService.updateChatAssistant(_conversationId) { assistant }
        }
    }

    // 新会话开始前归入抽屉里选中的文件夹
    suspend fun updateDraftFolder(folderId: Uuid?) {
        chatService.updateDraftConversationFolder(_conversationId, folderId)
    }

    // 设置聊天模型
    fun setChatModel(model: Model) {
        viewModelScope.launch {
            chatService.perform(_conversationId, ConversationAction.Configure(modelId = model.id))
        }
    }

    // 切换搜索方式
    fun updateSearch(enableWebSearch: Boolean, builtInSearch: Boolean) {
        viewModelScope.launch {
            chatService.perform(_conversationId, ConversationAction.Search(enableWebSearch, builtInSearch))
        }
    }

    /**
     * 处理消息发送
     *
     * @param content 消息内容
     * @param answer 是否触发消息生成，如果为false，则仅添加消息到消息列表中
     */
    fun handleMessageSend(content: List<UIMessagePart>, answer: Boolean = true) {
        if (content.isEmptyInputMessage()) return
        onMessageSubmitted()
        analytics.logEvent("ai_send_message", null)

        chatService.submit(_conversationId, ConversationAction.Send(content, answer))
    }

    fun handleMessageEdit(parts: List<UIMessagePart>, messageId: Uuid) {
        if (parts.isEmptyInputMessage()) return
        onEditSubmitted()
        analytics.logEvent("ai_edit_message", null)

        viewModelScope.launch {
            chatService.perform(_conversationId, ConversationAction.Edit(messageId, parts))
        }
    }

    fun handleCompressContext(additionalPrompt: String, keepRecentMessages: Int) {
        viewModelScope.launch {
            runCatching {
                chatService.perform(_conversationId, ConversationAction.Compress(additionalPrompt, keepRecentMessages))
            }.onFailure {
                chatService.addError(
                    it,
                    _conversationId,
                    title = context.getString(R.string.error_title_compress_conversation)
                )
            }
        }
    }

    fun handleCompactAttachments(keepRecentMessages: Int): Job {
        return viewModelScope.launch {
            runCatching {
                chatService.perform(_conversationId, ConversationAction.CompactAttachments(keepRecentMessages))
            }.onFailure {
                chatService.addError(it, title = context.getString(R.string.error_title_compact_attachments))
            }
        }
    }

    fun restoreAttachment(messageId: Uuid, partIndex: Int) {
        viewModelScope.launch {
            runCatching {
                chatService.perform(_conversationId, ConversationAction.RestoreAttachment(messageId, partIndex))
            }.onFailure {
                chatService.addError(it, title = context.getString(R.string.error_title_compact_attachments))
            }
        }
    }

    fun handleTrimHistory(keepRecentMessages: Int): Job {
        return viewModelScope.launch {
            runCatching {
                chatService.perform(_conversationId, ConversationAction.Trim(keepRecentMessages))
            }.onFailure {
                chatService.addError(it, title = context.getString(R.string.error_title_trim_history))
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

    suspend fun forkMessage(message: UIMessage): Conversation {
        return chatService.perform(_conversationId, ConversationAction.Fork(message.id)).fork!!
    }

    fun deleteMessage(message: UIMessage) {
        viewModelScope.launch {
            chatService.perform(_conversationId, ConversationAction.Delete(message.id, failIfMissing = false))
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

    fun regenerateAtMessage(message: UIMessage) {
        analytics.logEvent("ai_regenerate_at_message", null)
        chatService.submit(_conversationId, ConversationAction.Regenerate(message.id))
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

    internal val debugLeases = chatService.debugLeases.map { all ->
        all.filterKeys { it.first == _conversationId }.mapKeys { it.key.second }
    }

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

    suspend fun loadDiagnosticCandidates() = conversationRepository.diagnosticCandidates(_conversationId)

    fun diagnosticTargets() = chatService.diagnosticTargets(_conversationId).associate { it.conversationId to it.shortId }

    suspend fun authorizeDiagnostic(targetId: Uuid) = chatService.authorizeDiagnostics(_conversationId, targetId) != null

    fun revokeDiagnostic(targetId: Uuid) {
        chatService.revokeDiagnostics(_conversationId, targetId)
    }

    fun stopGeneration() {
        viewModelScope.launch {
            chatService.perform(_conversationId, ConversationAction.Stop)
        }
    }

    fun updateTitle(title: String) {
        viewModelScope.launch {
            chatService.perform(_conversationId, ConversationAction.SetTitle(title))
        }
    }

    fun deleteConversation(conversation: Conversation): Job {
        val currentKey = activeDraftKey
        if (conversation.id == _conversationId) {
            conversationDeleted = true
            activeDraftKey = null
            inputState.clearInput()
            if (currentKey is DraftKey.NewChat) {
                chatService.discardAssistantNewChatDraft(currentKey.assistantId)
            }
        }
        return viewModelScope.launch {
            chatService.deleteConversation(conversation.id)
        }
    }

    fun updatePinnedStatus(conversation: Conversation) {
        viewModelScope.launch {
            chatService.toggleConversationPinned(conversation.id)
        }
    }

    fun moveConversationToAssistant(conversation: Conversation, targetAssistantId: Uuid) {
        viewModelScope.launch {
            chatService.moveConversationToAssistant(conversation.id, targetAssistantId)
            if (conversation.id == _conversationId) {
                settingsStore.selectAssistant(targetAssistantId)
            }
        }
    }

    fun translateMessage(message: UIMessage, targetLanguage: Locale) {
        chatService.translateMessage(_conversationId, message, targetLanguage)
    }

    fun generateTitle(conversation: Conversation, force: Boolean = false) {
        viewModelScope.launch {
            chatService.generateTitle(conversation.id, force)
        }
    }

    fun clearTranslationField(messageId: Uuid) {
        viewModelScope.launch {
            chatService.clearTranslationField(_conversationId, messageId)
        }
    }

    fun selectMessageNode(nodeId: Uuid, selectIndex: Int) {
        viewModelScope.launch {
            try {
                chatService.perform(_conversationId, ConversationAction.Select(nodeId, selectIndex))
            } catch (e: ApiException) {
                // 界面上的分支已经过时（比如刚被清理掉），切换不了就算了
                Log.w(TAG, "selectMessageNode: ${e.message}")
            }
        }
    }

    fun updateConversationSystemPrompt(systemPrompt: String?) {
        viewModelScope.launch {
            chatService.perform(_conversationId, ConversationAction.SetPrompt(systemPrompt))
        }
    }

    fun updateWorkspaceCwd(workspaceCwd: String?) {
        viewModelScope.launch {
            chatService.updateWorkspaceCwd(_conversationId, workspaceCwd)
        }
    }

    fun updateContextPolicy(policy: ConversationContextPolicy) {
        val id = _conversationId
        viewModelScope.launch { chatService.perform(id, ConversationAction.Policy(policy)) }
    }

    suspend fun manageContext(command: ContextCommand) = chatService.perform(_conversationId, ConversationAction.Context(command)).context!!

    suspend fun reviseCheckpoint(checkpointId: Uuid, text: String?, version: String) {
        chatService.perform(_conversationId, ConversationAction.Revise(checkpointId, text, version))
    }

    fun updateWorkspaceHostAccess(enabled: Boolean) {
        viewModelScope.launch {
            chatService.updateWorkspaceHostAccess(_conversationId, enabled)
        }
    }

    fun toggleMessageFavorite(node: MessageNode) {
        viewModelScope.launch {
            val currentlyFavorited = favoriteRepository.isNodeFavorited(_conversationId, node.id)
            if (currentlyFavorited) {
                favoriteRepository.removeNodeFavorite(_conversationId, node.id)
            } else {
                favoriteRepository.addNodeFavorite(
                    NodeFavoriteTarget(
                        conversationId = _conversationId,
                        conversationTitle = conversation.value.title,
                        nodeId = node.id,
                        node = node
                    )
                )
            }

            chatService.setNodeFavorite(_conversationId, node.id, favorite = !currentlyFavorited)
        }
    }

}
