package me.rerere.rikkahub.ui.components.ai

import me.rerere.rikkahub.service.Choice
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.service.ConversationAction
import me.rerere.rikkahub.service.InboxState
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionProvider
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.pages.chat.VoicePhase
import me.rerere.rikkahub.ui.pages.chat.VoiceSessionState
import kotlin.uuid.Uuid

@Composable
fun ChatInput(
    state: ChatInputState,
    loading: Boolean,
    settings: Settings,
    // 会话视角下的助手和模型：会话开始后以会话上固定的配置为准
    assistant: Assistant,
    chatModel: Model?,
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    completionProviders: List<ChatCompletionProvider> = emptyList(),
    onUpdateChatModel: (Model) -> Unit,
    onChoice: (Choice) -> Unit,
    contextPolicy: ConversationContextPolicy,
    onUsage: () -> Unit,
    onUpdateContextPolicy: (ConversationAction.Policy) -> Unit,
    onMoreClick: () -> Unit,
    onSendClick: () -> Unit,
    onLongSendClick: () -> Unit,
    reasoning: me.rerere.ai.provider.ReasoningOptions? = null,
    search: me.rerere.rikkahub.service.SearchPlan? = null,
    onSearchOnly: (() -> Unit)? = null,
    supplementPanel: @Composable () -> Unit = {},
    messageQueue: InboxState = InboxState(),
    onRemoveQueuedMessage: (Uuid) -> Unit = {},
    onBeginEditQueuedMessage: (Uuid) -> QueuedMessage? = { null },
    onFinishEditQueuedMessage: (Uuid, List<UIMessagePart>, (Boolean) -> Unit) -> Unit = { _, _, _ -> },
    onCancelEditQueuedMessage: (Uuid) -> Unit = {},
    onResumeMessageQueue: () -> Unit = {},
    runningBackgroundTasks: Int = 0,
    onShowBackgroundTasks: () -> Unit = {},
    workspaceHostAccess: Boolean = false,
    acpLabel: String? = null,
    onDisableWorkspaceHostAccess: () -> Unit = {},
    onStartVoiceMode: (() -> Unit)? = null,
    voiceState: VoiceSessionState = VoiceSessionState(),
    onStopVoiceMode: () -> Unit = {},
) {
    val containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    val themeShape = MaterialTheme.shapes.largeIncreased
    val containerShape = RoundedCornerShape(
        topStart = themeShape.topStart,
        topEnd = themeShape.topEnd,
        bottomEnd = themeShape.bottomEnd,
        bottomStart = themeShape.bottomStart,
    )
    val modelListState = rememberModelListState(
        modelId = chatModel?.id,
        providers = settings.providers,
        type = ModelType.CHAT,
    )

    fun dispatchPrimary() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        onSendClick()
    }

    fun dispatchSecondary() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        onLongSendClick()
    }

    // 底部渐变遮罩：从输入区顶部一直过渡到屏幕底部（键盘弹出时到键盘上沿），避免消息透到系统导航栏
    val scrimColor = MaterialTheme.colorScheme.background
    val imeInsets = WindowInsets.ime
    Surface(
        color = Color.Transparent,
        modifier = Modifier.drawWithCache {
            val brush = Brush.verticalGradient(
                colors = listOf(scrimColor.copy(alpha = 0f), scrimColor),
                startY = 0f,
                endY = (size.height - imeInsets.getBottom(this)).coerceAtLeast(1f),
            )
            onDrawBehind { drawRect(brush) }
        },
    ) {
        Column(
            modifier = modifier
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 8.dp)
                .padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            supplementPanel()
            ChatStatusStrip(
                messageQueue = messageQueue,
                onRemoveQueuedMessage = onRemoveQueuedMessage,
                onBeginEditQueuedMessage = onBeginEditQueuedMessage,
                onFinishEditQueuedMessage = onFinishEditQueuedMessage,
                onCancelEditQueuedMessage = onCancelEditQueuedMessage,
                onResumeMessageQueue = onResumeMessageQueue,
                runningBackgroundTasks = runningBackgroundTasks,
                onShowBackgroundTasks = onShowBackgroundTasks,
                workspaceHostAccess = workspaceHostAccess,
                hasBoundWorkspace = assistant.workspaceId != null,
                onDisableWorkspaceHostAccess = onDisableWorkspaceHostAccess,
                acpLabel = acpLabel,
                onOpenControlCenter = onMoreClick,
            )

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(containerShape)
                    .chatInputHaze(
                        hazeState = hazeState,
                        displaySetting = settings.displaySetting,
                        containerColor = containerColor,
                        shape = containerShape,
                    ),
                shape = containerShape,
                tonalElevation = 0.dp,
                color = if (settings.displaySetting.enableBlurEffect) Color.Transparent else containerColor,
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (voiceState.phase == VoicePhase.Off && !state.isEditing() && onSearchOnly != null &&
                        search?.delivery == me.rerere.rikkahub.data.ai.SearchDelivery.KEEP_FUNCTIONS
                    ) {
                        SearchOnlyAction(enabled = !state.isEmpty()) {
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            onSearchOnly()
                        }
                    }
                    if (voiceState.phase != VoicePhase.Off) {
                        Surface(
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            VoiceModeRow(
                                state = voiceState,
                                onStop = onStopVoiceMode,
                                onRetry = { onStartVoiceMode?.invoke() },
                            )
                        }
                    }

                    ChatComposerField(
                        state = state,
                        settings = settings,
                        assistant = assistant,
                        completionProviders = completionProviders,
                        onSendMessage = ::dispatchPrimary,
                    )

                    ChatComposerBar(
                        reasoning = reasoning,
                        state = state,
                        loading = loading,
                        assistant = assistant,
                        chatModel = chatModel,
                        modelListState = modelListState,
                        contextPolicy = contextPolicy,
                        onUsage = onUsage,
                        onChoice = onChoice,
                        onUpdateContextPolicy = onUpdateContextPolicy,
                        onMoreClick = onMoreClick,
                        onSendMessage = ::dispatchPrimary,
                        onLongSendMessage = ::dispatchSecondary,
                        voiceState = voiceState,
                    )
                }
            }
        }
    }

    ModelListSheet(
        state = modelListState,
        onSelect = onUpdateChatModel,
    )
}
