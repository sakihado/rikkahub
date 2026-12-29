package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.hugeicons.stroke.Clean
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.hugeicons.stroke.FavouriteCircle
import me.rerere.hugeicons.stroke.GitFork
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.hugeicons.stroke.Share04
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.TextSelection
import me.rerere.hugeicons.stroke.Translate
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.hugeicons.stroke.WebDesign01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.replyMarks
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.utils.copyMessageToClipboard
import me.rerere.rikkahub.utils.extractQuotedContentAsText
import me.rerere.rikkahub.utils.removeBracketedContent
import me.rerere.rikkahub.utils.toLocalString
import me.rerere.rikkahub.utils.toMessageTimeString
import me.rerere.rikkahub.utils.title
import me.rerere.ui.components.CompactIconButton
import me.rerere.ui.components.RikkaConfirmDialog

@Composable
fun ColumnScope.ChatMessageActionButtons(
    node: MessageNode,
    onUpdate: (MessageNode) -> Unit,
    onRegenerate: (expectedScope: String?) -> Unit,
    captureRegenerateScope: () -> String?,
    onContinue: (() -> Unit)? = null,
    onOpenActionSheet: () -> Unit,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
) {
    val message = node.currentMessage
    val context = LocalContext.current
    val settings = LocalSettings.current
    var pendingRetryScope by remember(message.id) { mutableStateOf<String?>(null) }
    var chooseRetry by remember(message.id) { mutableStateOf(false) }
    var showTranslateDialog by remember(message.id) { mutableStateOf(false) }
    var pendingRegenerateScope by remember(message.id) { mutableStateOf<String?>(null) }
    var showRegenerateConfirm by remember(message.id) { mutableStateOf(false) }

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        ChatMessageActionButton(
            icon = HugeIcons.Copy01,
            contentDescription = stringResource(R.string.copy),
            onClick = { context.copyMessageToClipboard(message) },
        )

        val hasBreakpointRetry = message.role != MessageRole.USER && onContinue != null
        ChatMessageActionButton(
            icon = HugeIcons.Refresh03,
            contentDescription = stringResource(R.string.regenerate),
            highlighted = hasBreakpointRetry,
            onClick = {
                val scope = captureRegenerateScope() ?: ""
                if (message.role == MessageRole.USER) {
                    pendingRegenerateScope = scope
                    showRegenerateConfirm = true
                } else if (onContinue != null) {
                    pendingRetryScope = scope
                    chooseRetry = true
                } else {
                    onRegenerate(scope)
                }
            },
        )

        if (message.role == MessageRole.ASSISTANT) {
            val tts = LocalTTSState.current
            val isSpeaking by tts.isSpeaking.collectAsState()
            val isAvailable by tts.isAvailable.collectAsState()
            // 朗读中换成带底色的方角按钮
            IconToggleButton(
                checked = isSpeaking,
                onCheckedChange = { speak ->
                    if (speak) {
                        val text = message.toText()
                        var textToSpeak = text
                        if (settings.displaySetting.ttsOnlyReadQuoted) {
                            textToSpeak = textToSpeak.extractQuotedContentAsText() ?: textToSpeak
                        }
                        if (settings.displaySetting.ttsOnlyReadOutsideBrackets) {
                            textToSpeak = textToSpeak.removeBracketedContent() ?: textToSpeak
                        }
                        tts.speak(textToSpeak)
                    } else {
                        tts.stop()
                    }
                },
                shapes = IconButtonDefaults.toggleableShapes(),
                modifier = Modifier.size(IconButtonDefaults.extraSmallContainerSize()),
                enabled = isAvailable,
                colors = IconButtonDefaults.iconToggleButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    checkedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                    checkedContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ),
            ) {
                Icon(
                    imageVector = if (isSpeaking) HugeIcons.StopCircle else HugeIcons.VolumeHigh,
                    contentDescription = stringResource(R.string.tts),
                    modifier = Modifier.size(ActionIconSize),
                )
            }

            // Translation button
            if (onTranslate != null) {
                ChatMessageActionButton(
                    icon = HugeIcons.Translate,
                    contentDescription = stringResource(R.string.translate),
                    onClick = { showTranslateDialog = true },
                )
            }
        }

        ChatMessageActionButton(
            icon = HugeIcons.MoreVertical,
            contentDescription = stringResource(R.string.more_options),
            onClick = onOpenActionSheet,
        )

        ChatMessageBranchSelector(
            node = node,
            onUpdate = onUpdate,
        )

        if (settings.displaySetting.showDateTimeInMessage) {
            Text(
                text = message.createdAt.toJavaLocalDateTime().toMessageTimeString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }

    // Translation dialog
    if (showTranslateDialog && onTranslate != null) {
        LanguageSelectionDialog(
            onLanguageSelected = { language ->
                showTranslateDialog = false
                onTranslate(message, language)
            },
            onClearTranslation = {
                showTranslateDialog = false
                onClearTranslation(message)
            },
            onDismissRequest = {
                showTranslateDialog = false
            },
        )
    }

    if (chooseRetry && onContinue != null) {
        RetryChoiceSheet(
            onContinue = {
                chooseRetry = false
                pendingRetryScope = null
                onContinue()
            },
            onRegenerate = {
                val scope = pendingRetryScope
                chooseRetry = false
                pendingRetryScope = null
                onRegenerate(scope)
            },
            onDismissRequest = {
                chooseRetry = false
                pendingRetryScope = null
            },
        )
    }
    // Regenerate confirmation dialog
    RikkaConfirmDialog(
        show = showRegenerateConfirm,
        title = stringResource(R.string.regenerate),
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            val scope = pendingRegenerateScope
            showRegenerateConfirm = false
            pendingRegenerateScope = null
            onRegenerate(scope)
        },
        onDismiss = {
            showRegenerateConfirm = false
            pendingRegenerateScope = null
        },
        text = { Text(stringResource(R.string.regenerate_confirm_message)) }
    )
}

private val ActionIconSize = 18.dp

// 消息下方的小号图标按钮，按下时圆形收成方角；高亮态用于提示点击会弹出断点续跑选项
@Composable
private fun ChatMessageActionButton(
    icon: ImageVector,
    contentDescription: String,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    CompactIconButton(
        icon = icon,
        contentDescription = contentDescription,
        iconSize = ActionIconSize,
        onClick = onClick,
        colors = if (highlighted) {
            IconButtonDefaults.iconButtonColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        } else {
            IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)
        },
    )
}

@Composable
private fun RetryChoiceSheet(
    onContinue: () -> Unit,
    onRegenerate: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        CardGroup(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
            item(
                onClick = onContinue,
                leadingContent = { Icon(HugeIcons.Play, null) },
                supportingContent = { Text(stringResource(R.string.agent_continue_desc)) },
            ) { Text(stringResource(R.string.agent_continue)) }
            item(
                onClick = onRegenerate,
                leadingContent = { Icon(HugeIcons.Refresh03, null) },
                supportingContent = { Text(stringResource(R.string.agent_regenerate_all_desc)) },
            ) { Text(stringResource(R.string.agent_regenerate_all)) }
        }
    }
}

private class MessageSheetAction(
    val icon: ImageVector,
    val label: String,
    val destructive: Boolean = false,
    val onClick: () -> Unit,
)

@Composable
fun ChatMessageActionsSheet(
    message: UIMessage,
    onDelete: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onFork: () -> Unit,
    onSelectAndCopy: () -> Unit,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onToggleGoogleThoughtSignatures: (() -> Unit)? = null,
    onWebViewPreview: () -> Unit,
    onDismissRequest: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        // WebView Preview (only show if message has text content)
        val hasTextContent = message.parts.filterIsInstance<UIMessagePart.Text>()
            .any { it.text.isNotBlank() }
        val controls = LocalContextControls.current
        val status = controls?.history?.statusFor(message.id)
        val actions = buildList {
            add(MessageSheetAction(HugeIcons.TextSelection, stringResource(R.string.select_and_copy), onClick = onSelectAndCopy))
            if (hasTextContent) {
                add(MessageSheetAction(HugeIcons.WebDesign01, stringResource(R.string.render_with_webview), onClick = onWebViewPreview))
            }
            add(MessageSheetAction(HugeIcons.Edit01, stringResource(R.string.edit), onClick = onEdit))
            add(MessageSheetAction(HugeIcons.Share04, stringResource(R.string.share), onClick = onShare))
            add(MessageSheetAction(HugeIcons.GitFork, stringResource(R.string.create_fork), onClick = onFork))
            if (onToggleFavorite != null) {
                add(
                    MessageSheetAction(
                        icon = HugeIcons.FavouriteCircle,
                        label = stringResource(
                            if (isFavorite) R.string.chat_message_remove_favorite
                            else R.string.chat_message_add_favorite
                        ),
                        onClick = onToggleFavorite,
                    )
                )
            }
            if (onToggleGoogleThoughtSignatures != null) {
                add(
                    MessageSheetAction(
                        icon = HugeIcons.Refresh03,
                        label = stringResource(
                            if (message.ignoreGoogleThoughtSignatures) R.string.chat_message_restore_google_signatures
                            else R.string.chat_message_ignore_google_signatures
                        ),
                        onClick = onToggleGoogleThoughtSignatures,
                    )
                )
            }
            if (controls != null && status != null) {
                if (status.editable && !controls.busy) {
                    if (!status.excluded && (status.hasBody || status.tools.isNotEmpty())) {
                        add(MessageSheetAction(HugeIcons.Clean, if (status.protected) "调整保护" else "保护原文",
                            onClick = { controls.open(ContextPage.Protect(message.id)) }))
                    }
                    if (status.canSummarize) add(MessageSheetAction(HugeIcons.Clean, "压缩本条消息",
                        onClick = { controls.open(ContextPage.Summary(message.id)) }))
                    if (status.tools.any { it.canTrim }) add(MessageSheetAction(HugeIcons.Clean,
                        stringResource(R.string.context_message_trim_tools),
                        onClick = { controls.open(ContextPage.Trim(message.id)) }))
                    add(MessageSheetAction(HugeIcons.Clean,
                        stringResource(if (status.excluded) R.string.context_message_include else R.string.context_message_exclude),
                        onClick = { controls.open(ContextPage.Exclusion(message.id)) }))
                }
                add(MessageSheetAction(HugeIcons.Clean, stringResource(R.string.context_message_detail),
                    onClick = { controls.open(ContextPage.Detail(message.id)) }))
            }
            add(MessageSheetAction(HugeIcons.Delete01, stringResource(R.string.delete), destructive = true, onClick = onDelete))
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val destructiveColors = ListItemDefaults.segmentedColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                leadingContentColor = MaterialTheme.colorScheme.onErrorContainer,
            )
            CardGroup {
                actions.forEach { action ->
                    item(
                        onClick = {
                            onDismissRequest()
                            action.onClick()
                        },
                        colors = if (action.destructive) destructiveColors else null,
                        leadingContent = { Icon(action.icon, contentDescription = null) },
                    ) { Text(action.label) }
                }
            }

            // Message Info
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                    Text(message.createdAt.toJavaLocalDateTime().toLocalString())
                    message.replyMarks().forEach { mark -> Text(mark.title(LocalContext.current)) }
                }
            }
        }
    }
}
