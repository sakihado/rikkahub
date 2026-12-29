package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.util.fastAll
import androidx.compose.ui.util.fastForEachIndexed
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.displayAnnotations
import me.rerere.ai.ui.hasGoogleThoughtSignatures
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.ai.util.isOmitted
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.DebugCardDecision
import me.rerere.rikkahub.service.ReplyContinuation
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.MarkdownDocumentCache
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.components.richtext.buildMarkdownPreviewHtml
import me.rerere.rikkahub.ui.components.richtext.rememberMarkdownBlockSpacing
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.components.ui.Favicon
import me.rerere.rikkahub.ui.components.ui.FaviconRow
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalWorkspaceId
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.ui.pages.chat.BubbleSegment
import me.rerere.rikkahub.ui.pages.chat.TimelineItem
import me.rerere.rikkahub.ui.pages.chat.document
import me.rerere.rikkahub.ui.theme.LocalChatFontFamily
import me.rerere.rikkahub.ui.theme.rememberChatFontFamily
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.openUrl
import me.rerere.rikkahub.utils.title
import me.rerere.rikkahub.utils.urlDecode
import me.rerere.ui.charts.ChartCard
import me.rerere.ui.charts.ChartSpec
import me.rerere.ui.components.RikkaConfirmDialog
import me.rerere.ui.diagnostics.RenderPart
import me.rerere.ui.diagnostics.renderMeasure
import me.rerere.ui.webview.WebViewContentCache
import java.util.Locale

private data class MessageMenuSnapshot(val forkPrefix: String?, val editVersion: String?, val deleteScope: String)

@Composable
internal fun ChatMessage(
    item: TimelineItem,
    first: Boolean,
    last: Boolean,
    documents: MarkdownDocumentCache,
    interactions: ChatUiInteractionState.Message,
    message: UIMessage,
    committedStats: UIMessage?,
    actionNode: MessageNode?,
    continuation: ReplyContinuation,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    model: Model? = null,
    assistant: Assistant? = null,
    lastMessage: Boolean = false,
    onFork: (expectedPrefix: String?) -> Unit,
    captureForkPrefix: () -> String?,
    onRegenerate: (expectedScope: String?) -> Unit,
    captureRegenerateScope: () -> String?,
    onContinue: (() -> Unit)? = null,
    onEdit: (editVersion: String?) -> Unit,
    captureEditVersion: () -> String?,
    onShare: () -> Unit,
    captureDeleteScope: () -> String,
    onDelete: (String) -> Unit,
    onUpdate: (MessageNode) -> Unit,
    onRestoreAttachment: ((partIndex: Int) -> Unit)? = null,
    onSetGoogleThoughtSignaturesIgnored: ((Boolean) -> Unit)? = null,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onDebugSendApproval: ((DebugCardDecision) -> Unit)? = null,
    exposure: DebugCardExposure? = null,
) {
    // 助手消息在第一个 token 之前也可能只有 Notice，那时要走下面的流程才有加载状态和操作栏
    if (message.role == MessageRole.USER && message.isNoticeOnly) {
        ChatMessageNotices(
            message = message,
            // 回复失败时这是最后一个节点，没有助手消息可以点重新生成
            onRetry = { onRegenerate(captureRegenerateScope() ?: "") }.takeIf { lastMessage && !loading },
            captureDeleteScope = captureDeleteScope,
            onDelete = onDelete,
            modifier = modifier,
        )
        return
    }
    val settings = LocalSettings.current.displaySetting
    val chatFontFamily = LocalChatFontFamily.current ?: rememberChatFontFamily(settings)
    val textStyle = LocalTextStyle.current.copy(
        fontSize = LocalTextStyle.current.fontSize * settings.fontSizeRatio,
        lineHeight = LocalTextStyle.current.lineHeight * settings.fontSizeRatio,
        fontFamily = chatFontFamily
    )
    var actionSnapshot by remember(message.id) { mutableStateOf<MessageMenuSnapshot?>(null) }
    var showSignatureRecoveryConfirm by remember(message.id) { mutableStateOf(false) }
    var showSelectCopySheet by remember(message.id) { mutableStateOf(false) }
    val navController = LocalNavController.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (first && !message.parts.isEmptyUIMessage()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                ChatMessageAssistantAvatar(
                    message = message,
                    model = model,
                    assistant = assistant,
                    loading = loading,
                    modifier = Modifier.weight(1f)
                )
                ChatMessageUserAvatar(
                    message = message,
                    avatar = settings.userAvatar,
                    nickname = settings.userNickname,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        CompositionLocalProvider(
            LocalTextStyle provides textStyle,
            LocalWorkspaceId provides assistant?.workspaceId?.toString(),
        ) {
            if (first) ContextLabel(message)
            ChatMessageBlock(
                item = item,
                documents = documents,
                interactions = interactions,
                assistant = assistant,
                message = message,
                loading = loading,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onDebugSendApproval = onDebugSendApproval,
                exposure = exposure,
                onUserMessageClick = if (message.role == MessageRole.USER) { { onEdit(captureEditVersion()) } } else null,
                onRestoreAttachment = onRestoreAttachment,
            )

            if (last && message.annotations.isNotEmpty()) {
                ChatMessageCitations(remember(message.annotations) { message.annotations.displayAnnotations() })
            }
        }
        if (last) {
            val showActions = actionNode != null && if (lastMessage) !loading else !message.parts.isEmptyUIMessage()

            val motionScheme = MaterialTheme.motionScheme
            AnimatedVisibility(
                visible = showActions,
                enter = slideInVertically(motionScheme.defaultSpatialSpec()) { it / 2 } +
                    fadeIn(motionScheme.defaultEffectsSpec()),
                exit = slideOutVertically(motionScheme.fastSpatialSpec()) { it / 2 } +
                    fadeOut(motionScheme.fastEffectsSpec())
            ) {
                // Exit animations may outlive the committed row. Never send a display overlay to an action.
                if (actionNode == null) return@AnimatedVisibility
                Column(
                    modifier = Modifier.animateContentSize(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (onContinue != null) {
                        BreakpointCard(message.stopReason, onContinue)
                    } else if (continuation.blocksDecision) {
                        Text(
                            stringResource(if (continuation == ReplyContinuation.EXCLUDED) R.string.agent_excluded else R.string.agent_choose_model),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    ChatMessageActionButtons(
                        onRegenerate = onRegenerate,
                        captureRegenerateScope = captureRegenerateScope,
                        onContinue = onContinue,
                        node = actionNode,
                        onUpdate = onUpdate,
                        onOpenActionSheet = {
                            actionSnapshot = MessageMenuSnapshot(captureForkPrefix(), captureEditVersion(), captureDeleteScope())
                        },
                        onTranslate = onTranslate,
                        onClearTranslation = onClearTranslation
                    )
                }
            }

            if (message.ignoreGoogleThoughtSignatures) {
                Text(
                    text = stringResource(R.string.chat_message_google_signatures_ignored),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }

            EditedFilesList(
                parts = message.parts,
                assistant = assistant,
            )

            if (committedStats != null) ProvideTextStyle(textStyle) {
                ChatMessageNerdLine(
                    message = committedStats,
                    snapshot = committedStats.inlineUsage(interactions.inlineUsage),
                )
            }

        }
    }
    if (!last) return
    // The sheet dismisses before invoking its action. Capture the immutable values here.
    val opened = actionSnapshot
    if (opened != null && actionNode != null) {
        ChatMessageActionsSheet(
            message = actionNode.currentMessage,
            onEdit = { onEdit(opened.editVersion) },
            onDelete = { onDelete(opened.deleteScope) },
            onShare = onShare,
            onFork = { onFork(opened.forkPrefix) },
            onSelectAndCopy = {
                showSelectCopySheet = true
            },
            isFavorite = isFavorite,
            onToggleFavorite = onToggleFavorite,
            onToggleGoogleThoughtSignatures = onSetGoogleThoughtSignaturesIgnored?.takeIf {
                message.role == MessageRole.ASSISTANT &&
                    (message.ignoreGoogleThoughtSignatures || message.hasGoogleThoughtSignatures())
            }?.let { callback ->
                {
                    if (message.ignoreGoogleThoughtSignatures) callback(false)
                    else showSignatureRecoveryConfirm = true
                }
            },
            onWebViewPreview = {
                val textContent = message.parts
                    .filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()
                if (textContent.isNotBlank()) {
                    val htmlContent = buildMarkdownPreviewHtml(
                        context = context,
                        markdown = textContent,
                        colorScheme = colorScheme
                    )
                    val contentId = WebViewContentCache.store(context.cacheDir, htmlContent)
                    navController.navigate(Screen.WebView(contentId = contentId))
                }
            },
            onDismissRequest = { actionSnapshot = null }
        )
    }

    RikkaConfirmDialog(
        show = showSignatureRecoveryConfirm,
        title = stringResource(R.string.chat_message_ignore_google_signatures),
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            showSignatureRecoveryConfirm = false
            onSetGoogleThoughtSignaturesIgnored?.invoke(true)
        },
        onDismiss = { showSignatureRecoveryConfirm = false },
        text = { Text(stringResource(R.string.chat_message_ignore_google_signatures_description)) },
    )

    if (showSelectCopySheet) {
        ChatMessageCopySheet(
            message = message,
            onDismissRequest = {
                showSelectCopySheet = false
            }
        )
    }
}

@Composable
private fun ChatMessageBlock(
    item: TimelineItem,
    documents: MarkdownDocumentCache,
    interactions: ChatUiInteractionState.Message,
    assistant: Assistant?,
    message: UIMessage,
    loading: Boolean,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onDebugSendApproval: ((DebugCardDecision) -> Unit)? = null,
    exposure: DebugCardExposure? = null,
    onUserMessageClick: (() -> Unit)? = null,
    onRestoreAttachment: ((partIndex: Int) -> Unit)? = null,
) {
    val context = LocalContext.current
    val contextMessageId = message.id
    val settings = LocalSettings.current
    val partsState by rememberUpdatedState(message.parts)
    val handleClickCitation: (String) -> Unit = remember(context) {
        handler@{ citationId ->
            partsState.forEach { part ->
                if (part is UIMessagePart.Tool && part.toolName == "search_web" && part.isExecuted) {
                    val outputText = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                    val items =
                        runCatching { JsonInstant.parseToJsonElement(outputText).jsonObject["items"]?.jsonArray }.getOrNull()
                            ?: return@forEach
                    items.forEach { item ->
                        val id = item.jsonObject["id"]?.jsonPrimitive?.content ?: return@forEach
                        val url = item.jsonObject["url"]?.jsonPrimitive?.content ?: return@forEach
                        if (citationId == id) {
                            context.openUrl(url)
                            return@handler
                        }
                    }
                }
            }
        }
    }
    TimelineBlock(
        item = item,
        message = message,
        documents = documents,
        onClickCitation = handleClickCitation,
        onUserMessageClick = onUserMessageClick,
        thinking = { block ->
            val isReasoningOnlyBlock = block.steps.fastAll { it is ThinkingStep.ReasoningStep }
            val chainOfThoughtStyle = settings.displaySetting.chainOfThoughtStyle
            val isSingleStep = block.steps.size == 1
            val group = interactions.group(block.steps.first().index)
            ChainOfThought(
                expanded = group.expanded,
                onExpandedChange = { group.expanded = it },
                modifier = Modifier.renderMeasure(RenderPart.STEPS, block.steps.size).animateContentSize(),
                steps = block.steps,
                collapsedVisibleCount = block.collapsedVisibleCount,
                collapsedAdaptiveWidth = isReasoningOnlyBlock,
                style = chainOfThoughtStyle,
                collapsedSummary = if (isSingleStep) {
                    null
                } else {
                    { ThinkingStepsSummary(steps = block.steps, loading = loading) }
                },
                cardColors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = settings.displaySetting.bubbleOpacity),
                ),
            ) { step ->
                when (step) {
                    is ThinkingStep.ReasoningStep -> {
                        key(contextMessageId, step.index, step.reasoning.createdAt) {
                            ChatMessageReasoningStep(
                                interaction = interactions.reasoning(step.index, step.reasoning.createdAt),
                                reasoning = step.reasoning,
                                collapsedAdaptiveWidth = isReasoningOnlyBlock,
                            )
                        }
                    }

                    is ThinkingStep.ToolStep -> {
                        key(contextMessageId, step.index, step.tool.approvalId) {
                            ChatMessageToolStep(
                                interaction = interactions.tool(step.index, step.tool.approvalId),
                                tool = step.tool,
                                parent = message,
                                partIndex = step.index,
                                loading = loading && !step.tool.isExecuted && !step.tool.retired,
                                assistant = assistant,
                                onToolApproval = onToolApproval,
                                onToolAnswer = onToolAnswer,
                                onDebugSendApproval = onDebugSendApproval,
                                exposure = exposure,
                                onRestoreTrimmed = toolContextAction(contextMessageId, step.index),
                            )
                        }
                    }

                    is ThinkingStep.ServerToolStep -> {
                        key(contextMessageId, step.index, step.tool.toolCallId) {
                            ChatMessageServerToolStep(
                                tool = step.tool,
                                active = loading && step.index >= (message.committedPartCount ?: 0),
                                onRestoreTrimmed = toolContextAction(contextMessageId, step.index),
                            )
                        }
                    }

                    is ThinkingStep.NoticeStep -> ChatMessageNoticeStep(
                        notice = step.notice,
                        interaction = interactions.notice(step.index),
                    )
                }
            }
        },
        attachment = { block ->
            when (val part = block.part) {
                is UIMessagePart.Video -> {
                    AttachmentOmission(part, block.partIndex, onRestoreAttachment) {
                        ChatMessageMediaTile(
                            icon = HugeIcons.Video01,
                            onClick = { context.openLocalFile(part.url) },
                        )
                    }
                }

                is UIMessagePart.Audio -> {
                    AttachmentOmission(part, block.partIndex, onRestoreAttachment) {
                        ChatMessageMediaTile(
                            icon = HugeIcons.MusicNote03,
                            onClick = { context.openLocalFile(part.url) },
                        )
                    }
                }

                is UIMessagePart.Image -> {
                    val isImageLoading =
                        part.url.isBlank() || part.url.matches(Regex("^data:image/[^;]*;base64,\\\\s*$"))
                    AttachmentOmission(part, block.partIndex, onRestoreAttachment) {
                        if (isImageLoading) {
                            Box(
                                modifier = Modifier
                                    .size(72.dp)
                                    .clip(MaterialTheme.shapes.large)
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .shimmer(isLoading = true)
                            )
                        } else {
                            ZoomableAsyncImage(
                                model = part.url,
                                contentDescription = null,
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.large)
                                    .height(72.dp)
                            )
                        }
                    }
                }

                is UIMessagePart.Document -> {
                    AttachmentOmission(part, block.partIndex, onRestoreAttachment) {
                        ChatMessageFileChip(
                            text = part.fileName,
                            onClick = { context.openLocalFile(part.url) },
                            icon = {
                                when (part.mime) {
                                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> {
                                        Icon(
                                            painter = painterResource(R.drawable.docx),
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }

                                    "application/pdf" -> {
                                        Icon(
                                            painter = painterResource(R.drawable.pdf),
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }

                                    else -> {
                                        Icon(
                                            imageVector = HugeIcons.File02,
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            },
                        )
                    }
                }

                else -> Unit
            }
        },
        translation = { content ->
            CollapsibleTranslationText(interactions, content, handleClickCitation)
        },
    )
}

/** Single dispatcher for the virtualized chat and the static long image. Both use the same
 * document slices, bubble settings, native charts and source part coordinates. */
@Composable
internal fun TimelineBlock(
    item: TimelineItem,
    message: UIMessage,
    documents: MarkdownDocumentCache,
    modifier: Modifier = Modifier,
    thinking: @Composable (TimelineItem.Thinking) -> Unit,
    attachment: @Composable (TimelineItem.Attachment) -> Unit,
    translation: @Composable (String) -> Unit,
    onClickCitation: (String) -> Unit = {},
    onUserMessageClick: (() -> Unit)? = null,
) {
    when (item) {
        is TimelineItem.Header, is TimelineItem.Footer -> Unit
        is TimelineItem.Source -> Text(
            text = item.mark.title(LocalContext.current),
            style = MaterialTheme.typography.labelMedium,
            color = if (item.mark.after != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.padding(vertical = 4.dp),
        )
        is TimelineItem.Thinking -> Box(modifier) { thinking(item) }
        is TimelineItem.Attachment -> Box(modifier) { attachment(item) }
        is TimelineItem.Translation -> Box(modifier) { translation(item.text) }
        is TimelineItem.Chart -> {
            val spec = remember(item.tool.input) { ChartSpec.fromJson(item.tool.inputAsJson()) }
            spec?.let { Box(modifier) { ChartCard(spec = it) } }
        }
        is TimelineItem.Markdown -> {
            val settings = LocalSettings.current.displaySetting
            val source = (message.parts[item.partIndex] as UIMessagePart.Text).text
            val document = remember(item, source, documents) { item.document(source, documents) }
            val segment = item.bubbleSegment
            val blockSpacing = rememberMarkdownBlockSpacing()
            val extraHeadingTop = if (
                segment.continuesFromPrevious &&
                document.blocks.firstOrNull() is me.rerere.bettertext.markdown.MarkdownBlock.Heading
            ) {
                blockSpacing / 2
            } else {
                0.dp
            }
            val body = @Composable {
                MarkdownBlock(
                    content = source,
                    document = document,
                    streaming = item.streaming,
                    onClickCitation = onClickCitation,
                )
            }
            when {
                message.role == MessageRole.USER -> ChatMessageBubble(
                    role = message.role,
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = settings.bubbleOpacity),
                    segment = segment,
                    interSliceSpacing = blockSpacing,
                    extraTopSpacing = extraHeadingTop,
                    onClick = onUserMessageClick,
                    modifier = modifier.padding(start = 24.dp),
                    content = body,
                )
                settings.showAssistantBubble -> ChatMessageBubble(
                    role = message.role,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = settings.bubbleOpacity),
                    segment = segment,
                    interSliceSpacing = blockSpacing,
                    extraTopSpacing = extraHeadingTop,
                    modifier = modifier,
                    content = body,
                )
                else -> Box(
                    modifier = modifier
                        .then(if (segment != BubbleSegment.SINGLE) Modifier.fillMaxWidth() else Modifier)
                        .padding(
                            top = extraHeadingTop,
                            bottom = if (segment.continuesIntoNext) blockSpacing else 0.dp,
                        ),
                ) {
                    body()
                }
            }
        }
    }
}

/**
 * 附件被「压缩附件」标记为省略时，在缩略图/文件条上盖一层半透明遮罩，点击恢复。
 * 原文件仍在本地，图片依然可以正常预览。
 */
@Composable
private fun AttachmentOmission(
    part: UIMessagePart,
    partIndex: Int,
    onRestore: ((partIndex: Int) -> Unit)?,
    content: @Composable () -> Unit,
) {
    if (onRestore == null || !part.isOmitted()) {
        content()
        return
    }
    Box {
        content()
        Box(
            modifier = Modifier
                .matchParentSize()
                .clip(MaterialTheme.shapes.large)
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f))
                .clickable { onRestore(partIndex) },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.chat_attachment_omitted),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.inverseOnSurface,
            )
        }
    }
}

internal val BubbleCorner = 24.dp
internal val BubbleTailCorner = 6.dp
private val BubblePressedCorner = 12.dp

internal fun bubbleShape(
    role: MessageRole,
    segment: BubbleSegment,
    corner: Dp = BubbleCorner,
): Shape {
    if (segment == BubbleSegment.MIDDLE) return RectangleShape
    val topStart = when {
        !segment.isBubbleStart -> 0.dp
        role == MessageRole.USER -> corner
        else -> BubbleTailCorner
    }
    val topEnd = when {
        !segment.isBubbleStart -> 0.dp
        role == MessageRole.USER -> BubbleTailCorner
        else -> corner
    }
    val bottomStart = if (segment.isBubbleEnd) corner else 0.dp
    val bottomEnd = if (segment.isBubbleEnd) corner else 0.dp
    return RoundedCornerShape(
        topStart = topStart,
        topEnd = topEnd,
        bottomEnd = bottomEnd,
        bottomStart = bottomStart,
    )
}

/**
 * 消息气泡：大圆角，靠头像一侧的顶角收紧；可点击时按下其余圆角也跟着收紧。
 * 多切片连续气泡（[BubbleSegment.FIRST] / [BubbleSegment.MIDDLE] / [BubbleSegment.LAST]）
 * 仅在整体首尾保留对应圆角与 10dp 外沿内边距，组内等宽无缝衔接并保留正常 Markdown 块间距。
 */
@Composable
private fun ChatMessageBubble(
    role: MessageRole,
    color: Color,
    modifier: Modifier = Modifier,
    segment: BubbleSegment = BubbleSegment.SINGLE,
    interSliceSpacing: Dp = 0.dp,
    extraTopSpacing: Dp = 0.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressProgress by animatePressProgress(interactionSource)
    val corner = lerp(BubbleCorner, BubblePressedCorner, pressProgress)
    val shape = bubbleShape(role = role, segment = segment, corner = corner)
    val contentColor = contentColorFor(color)
    val topPadding = (if (segment.isBubbleStart) 10.dp else 0.dp) + extraTopSpacing
    val bottomPadding = if (segment.isBubbleEnd) 10.dp else interSliceSpacing
    Box(
        modifier = modifier
            .then(if (segment != BubbleSegment.SINGLE) Modifier.fillMaxWidth() else Modifier)
            .then(if (shape === RectangleShape) Modifier else Modifier.clipDrawing(shape))
            .background(color)
            .then(
                if (onClick != null) {
                    Modifier.clickable(interactionSource = interactionSource, indication = ripple(), onClick = onClick)
                } else {
                    Modifier
                },
            )
            // MarkdownBlock 自带 4dp 的水平内边距
            .padding(start = 10.dp, end = 10.dp, top = topPadding, bottom = bottomPadding),
    ) {
        CompositionLocalProvider(LocalContentColor provides contentColor) { content() }
    }
}

/**
 * 只裁剪绘制内容，不像 [clip] 那样把形状设成图层轮廓。
 *
 * 四个角半径不同时图层轮廓是 Path，Compose 判断触摸点是否落在轮廓内时用 Path 求交，
 * 坐标超过 8192px 后 float 精度不够，求交结果为空，长消息下半部分（例如展开的长代码块）就收不到触摸了。
 */
private fun Modifier.clipDrawing(shape: Shape): Modifier = drawWithCache {
    val path = Path().apply { addOutline(shape.createOutline(size, layoutDirection, this@drawWithCache)) }
    onDrawWithContent {
        clipPath(path) { this@onDrawWithContent.drawContent() }
    }
}

@Composable
private fun ChatMessageCitations(annotations: List<UIMessageAnnotation>) {
    var expand by remember(annotations) { mutableStateOf(false) }
    val urls = remember(annotations) {
        annotations.map { annotation ->
            when (annotation) {
                is UIMessageAnnotation.UrlCitation -> annotation.url
            }
        }
    }
    Column(
        modifier = Modifier.animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ChatMessageFileChip(
            text = stringResource(R.string.citations_count, annotations.size),
            onClick = { expand = !expand },
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            icon = { FaviconRow(urls = urls, size = 18.dp) },
        )
        if (expand) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                ProvideTextStyle(
                    MaterialTheme.typography.labelMedium.copy(
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        annotations.fastForEachIndexed { index, annotation ->
                            when (annotation) {
                                is UIMessageAnnotation.UrlCitation -> {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Favicon(annotation.url, modifier = Modifier.size(20.dp))
                                        Text(
                                            text = buildAnnotatedString {
                                                append("${index + 1}. ")
                                                withLink(LinkAnnotation.Url(annotation.url)) {
                                                    append(annotation.title.urlDecode())
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
