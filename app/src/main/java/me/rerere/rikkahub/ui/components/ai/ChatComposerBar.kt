package me.rerere.rikkahub.ui.components.ai

import me.rerere.rikkahub.service.ConversationAction
import me.rerere.rikkahub.service.Choice
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ReasoningOptions
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ConversationContextPolicy
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.components.ui.KeepScreenOn
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.PermissionRecordAudio
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalASRState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.pages.chat.VoiceSessionState
import me.rerere.rikkahub.utils.SoundEffectPlayer
import me.rerere.ui.toast.ToastType
import org.koin.compose.koinInject

internal data class AsrDictationHandle(
    val state: ASRState,
    val onToggle: () -> Unit,
)

@Composable
internal fun rememberAsrDictationHandle(
    inputState: ChatInputState,
): AsrDictationHandle {
    val asr = LocalASRState.current
    val asrState by asr.state.collectAsState()
    val toaster = LocalToaster.current
    val hapticFeedback = LocalHapticFeedback.current
    val soundEffectPlayer: SoundEffectPlayer = koinInject()
    val asrPermission = rememberPermissionState(PermissionRecordAudio)
    PermissionManager(permissionState = asrPermission)

    var asrBaseText by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        soundEffectPlayer.preload(R.raw.asr_start, R.raw.asr_stop)
    }
    LaunchedEffect(asrState.status) {
        when (asrState.status) {
            ASRStatus.Listening -> {
                hapticFeedback.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                soundEffectPlayer.play(R.raw.asr_start)
            }

            ASRStatus.Stopping -> {
                hapticFeedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
                soundEffectPlayer.play(R.raw.asr_stop)
            }

            else -> {}
        }
    }
    LaunchedEffect(asrState.errorMessage) {
        asrState.errorMessage?.takeIf { it.isNotBlank() }?.let { message ->
            toaster.show(message = message, type = ToastType.Error)
        }
    }

    return AsrDictationHandle(
        state = asrState,
        onToggle = {
            when (asrState.status) {
                ASRStatus.Listening -> asr.stop()
                ASRStatus.Idle, ASRStatus.Error -> {
                    if (!asrPermission.allRequiredPermissionsGranted) {
                        asrPermission.requestPermissions()
                    } else {
                        asrBaseText = inputState.textContent.text.toString()
                        asr.start { transcript ->
                            val spacer = if (asrBaseText.isBlank() || transcript.isBlank()) "" else " "
                            inputState.setMessageText(asrBaseText + spacer + transcript)
                        }
                    }
                }

                ASRStatus.Connecting, ASRStatus.Stopping -> {}
            }
        },
    )
}

@Composable
internal fun ChatComposerBar(
    state: ChatInputState,
    loading: Boolean,
    assistant: Assistant,
    chatModel: Model?,
    reasoning: ReasoningOptions?,
    modelListState: ModelListState,
    contextPolicy: ConversationContextPolicy,
    onUsage: () -> Unit,
    onChoice: (Choice) -> Unit,
    onUpdateContextPolicy: (ConversationAction.Policy) -> Unit,
    onMoreClick: () -> Unit,
    onSendMessage: () -> Unit,
    onLongSendMessage: () -> Unit,
    voiceState: VoiceSessionState,
    modifier: Modifier = Modifier,
) {
    val asrHandle = rememberAsrDictationHandle(inputState = state)
    val asrState = asrHandle.state

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FilledTonalIconButton(
            onClick = onMoreClick,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Add01,
                contentDescription = stringResource(R.string.more_options),
                modifier = Modifier.size(20.dp),
            )
        }

        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            ModelPresetCapsule(
                assistant = assistant,
                model = chatModel,
                onClick = { modelListState.open() },
            )

            if (reasoning != null) {
                ReasoningButton(
                    options = reasoning,
                    reasoningLevel = reasoning.selected,
                    onUpdateReasoningLevel = {
                        onChoice(ConversationAction.Configure(reasoning = it))
                    },
                    onlyIcon = true,
                )
            }

            ContextPolicyButton(
                config = contextPolicy,
                onUsage = onUsage,
                onUpdateConfig = onUpdateContextPolicy,
                onlyIcon = true,
            )
        }

        if (!voiceState.isActive && (asrState.isAvailable || asrState.isRecording)) {
            AsrButton(
                state = asrState,
                onClick = asrHandle.onToggle,
            )
        }

        // 录音中熄屏会截断语音输入；两种情况共用一个，各放一个的话先结束的那个会清掉亮屏标记
        if (loading || asrState.isRecording) {
            KeepScreenOn()
        }

        AnimatedVisibility(
            visible = !asrState.isRecording,
            enter = fadeIn() + scaleIn(),
            exit = fadeOut() + scaleOut(),
        ) {
            SendButton(
                loading = loading,
                empty = state.isEmpty(),
                editing = state.isEditing(),
                onClick = onSendMessage,
                onLongClick = onLongSendMessage,
            )
        }
    }
}

@Composable
private fun ModelPresetCapsule(
    assistant: Assistant,
    model: Model?,
    onClick: () -> Unit,
) {
    val presetName = assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }
    val modelLabel = model?.displayName ?: stringResource(R.string.model_list_select_model)
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 220.dp)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (model != null) {
                AutoAIIcon(
                    name = model.modelId,
                    modifier = Modifier.size(20.dp),
                    color = Color.Transparent,
                )
            } else {
                Icon(
                    imageVector = HugeIcons.Brain02,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = "$presetName · $modelLabel",
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SendButton(
    loading: Boolean,
    empty: Boolean,
    editing: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val showStop = loading && empty && !editing
    val containerColor = when {
        showStop -> MaterialTheme.colorScheme.errorContainer
        empty -> MaterialTheme.colorScheme.surfaceContainerHigh
        else -> MaterialTheme.colorScheme.primary
    }
    val contentColor = when {
        showStop -> MaterialTheme.colorScheme.onErrorContainer
        empty -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        else -> MaterialTheme.colorScheme.onPrimary
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(36.dp)
            .testTag("chat_send_button")
            .clip(CircleShape)
            .combinedClickable(
                enabled = showStop || !empty,
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = CircleShape,
            color = containerColor,
            content = {},
        )
        Icon(
            imageVector = if (showStop) HugeIcons.Cancel01 else HugeIcons.ArrowUp02,
            contentDescription = stringResource(if (showStop) R.string.stop else R.string.send),
            tint = contentColor,
            modifier = Modifier.size(18.dp),
        )
    }
}
