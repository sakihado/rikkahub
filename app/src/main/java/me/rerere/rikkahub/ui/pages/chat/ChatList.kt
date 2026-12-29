package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.HistoryActionScopes
import me.rerere.rikkahub.data.ai.prefixKey
import me.rerere.rikkahub.data.ai.regenerateScope
import me.rerere.rikkahub.data.ai.selectedSource
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.service.continuation
import me.rerere.rikkahub.service.ReplyContinuation
import me.rerere.rikkahub.data.model.headerModel
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.withConversation
import me.rerere.rikkahub.data.model.replyNode
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ConversationDisplay
import me.rerere.rikkahub.service.DebugCardDecision
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.message.ChatUiInteractionState
import me.rerere.rikkahub.ui.components.message.LocalSubagentControls
import me.rerere.rikkahub.ui.components.message.SubagentControls
import me.rerere.rikkahub.ui.components.message.DebugCardExposure
import me.rerere.rikkahub.ui.components.richtext.LocalMarkdownDocumentCache
import me.rerere.rikkahub.ui.components.richtext.MarkdownDocumentCache
import me.rerere.rikkahub.ui.components.richtext.SelectableContent
import me.rerere.rikkahub.ui.components.ui.ErrorCardsDisplay
import me.rerere.rikkahub.ui.hooks.ImeLazyListAutoScroller
import me.rerere.rikkahub.ui.theme.ChatFontProvider
import me.rerere.rikkahub.utils.plus
import me.rerere.ui.diagnostics.RenderPart
import me.rerere.ui.diagnostics.renderMeasure
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private const val LoadingIndicatorKey = "LoadingIndicator"
private const val ScrollBottomKey = "ScrollBottomKey"

@Composable
internal fun ChatList(
    innerPadding: PaddingValues,
    display: ConversationDisplay,
    initialNodeId: Uuid? = null,
    initialized: Boolean = true,
    onInitialized: () -> Unit = {},
    state: LazyListState,
    previewListState: LazyListState,
    selectionState: ChatSelectionState,
    scrollAnchor: ChatScrollAnchorState,
    loading: Boolean,
    compressing: Boolean = false,
    processingStatus: String? = null,
    previewMode: Boolean,
    onPreviewModeChange: (Boolean) -> Unit,
    settings: Settings,
    hazeState: HazeState,
    errors: List<ChatError> = emptyList(),
    onDismissError: (Uuid) -> Unit = {},
    onClearAllErrors: () -> Unit = {},
    onRegenerate: (UIMessage, expectedScope: String?) -> Unit = { _, _ -> },
    onContinue: (Uuid) -> Unit = {},
    onEdit: (UIMessage, version: String?, readOnlyIndices: Set<Int>) -> Unit = { _, _, _ -> },
    onForkMessage: (UIMessage, expectedPrefix: String?) -> Unit = { _, _ -> },
    onDelete: (Uuid, String) -> Unit = { _, _ -> },
    onUpdateMessage: (MessageNode, version: String?) -> Unit = { _, _ -> },
    onRestoreAttachment: ((Uuid, Int, version: String?) -> Unit)? = null,
    onSetGoogleThoughtSignaturesIgnored: ((Uuid, Boolean) -> Unit)? = null,
    onClickSuggestion: (String) -> Unit = {},
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onDebugSendApproval: ((DebugCardDecision) -> Unit)? = null,
    onDebugSendCardShown: ((toolCallId: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    onSupplementalPromptChange: ((String?) -> Unit)? = null,
    subagentControls: SubagentControls? = null,
) {
    val conversation = display.committed
    val documents = remember(conversation.id) { MarkdownDocumentCache() }
    val projection = rememberTimeline(display, documents, settings.timelineConfig()) ?: return
    val indexMap = projection.indexMap
    LaunchedEffect(state, initialNodeId, indexMap.nodeIds.isNotEmpty()) {
        if (!initialized && indexMap.itemCount != 0) {
            val target = initialNodeId?.let(indexMap::first)
            if (target != null) state.requestScrollToItem(target)
            else if (!scrollAnchor.scrollPending) {
                val count = snapshotFlow { state.layoutInfo.totalItemsCount }.first { it > indexMap.lastItem }
                state.requestScrollToItem(count - 1)
            }
            onInitialized()
        }
    }
    val previewProgress = rememberPreviewSwipeProgress(previewMode)
    val scope = rememberCoroutineScope()
    val currentPreviewMode by rememberUpdatedState(previewMode)
    val currentOnPreviewModeChange by rememberUpdatedState(onPreviewModeChange)
    val currentConversation by rememberUpdatedState(conversation)
    val swipeToConversationMap by rememberUpdatedState(settings.displaySetting.swipeToConversationMap)
    val layoutDirection = LocalLayoutDirection.current
    val layoutDirectionSign = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
    // 概览页只在露出来的时候组合，平时不占资源
    val showPreview by remember { derivedStateOf { previewProgress.value > 0f } }
    val showNormal by remember { derivedStateOf { previewProgress.value < 1f } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .previewSwipeGesture(
                progress = previewProgress,
                scope = scope,
                layoutDirection = layoutDirection,
                // 关掉左滑进入后，从菜单打开的对话地图仍然可以右滑返回
                canEnterPreview = { swipeToConversationMap && currentConversation.messageNodes.isNotEmpty() },
                isPreviewMode = { currentPreviewMode },
                onPreviewModeChange = { currentOnPreviewModeChange(it) },
            ),
    ) {
        // 两页像翻页一样整体平移：聊天页向左滑出，概览页从右侧跟进
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val p = previewProgress.value
                    translationX = -p * size.width * layoutDirectionSign
                    alpha = if (showNormal) 1f - p * 0.4f else 0f
                },
        ) {
            CompositionLocalProvider(
                LocalMarkdownDocumentCache provides documents,
                LocalSubagentControls provides subagentControls,
            ) {
                ChatListNormal(
                    innerPadding = innerPadding,
                    conversation = conversation,
                    projection = projection,
                    previewId = display.preview?.messageId,
                    documents = documents,
                    state = state,
                    scrollAnchor = scrollAnchor,
                    loading = loading,
                    compressing = compressing,
                    processingStatus = processingStatus,
                    settings = settings,
                    hazeState = hazeState,
                    errors = errors,
                    onDismissError = onDismissError,
                    onClearAllErrors = onClearAllErrors,
                    onRegenerate = onRegenerate,
                    onContinue = onContinue,
                    onEdit = onEdit,
                    onForkMessage = onForkMessage,
                    onDelete = onDelete,
                    onUpdateMessage = onUpdateMessage,
                    onRestoreAttachment = onRestoreAttachment,
                    onSetGoogleThoughtSignaturesIgnored = onSetGoogleThoughtSignaturesIgnored,
                    onClickSuggestion = onClickSuggestion,
                    onTranslate = onTranslate,
                    onClearTranslation = onClearTranslation,
                    onToolApproval = onToolApproval,
                    onToolAnswer = onToolAnswer,
                    onDebugSendApproval = onDebugSendApproval,
                    onDebugSendCardShown = onDebugSendCardShown.takeIf { showNormal && !previewMode },
                    onToggleFavorite = onToggleFavorite,
                    onConversationSystemPromptChange = onConversationSystemPromptChange,
                    onSupplementalPromptChange = onSupplementalPromptChange,
                    selectionState = selectionState,
                )
            }
        }

        if (showPreview) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val p = previewProgress.value
                        translationX = (1f - p) * size.width * layoutDirectionSign
                        alpha = 0.4f + p * 0.6f
                    },
            ) {
                ChatListPreview(
                    innerPadding = innerPadding,
                    conversation = conversation,
                    chatListState = state,
                    listState = previewListState,
                    settings = settings,
                    hazeState = hazeState,
                    indexMap = indexMap,
                    onJumpToMessage = { id ->
                        scrollAnchor.pinned = false
                        indexMap.first(id)?.let { state.requestScrollToItem(it) }
                        onPreviewModeChange(false)
                    },
                )
            }
        }
    }
}

// 顶部渐隐：消息滚到标题栏下面时逐渐透明，从状态栏一直淡出到标题栏下沿之外，保证标题可读。
// 让内容自己变透明而不是盖一层背景色，背景图和动态渐变背景才不会被盖住。
internal fun Modifier.topFadingEdge(height: Dp): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithCache {
        val fadeHeight = height.toPx()
        val brush = Brush.verticalGradient(
            0f to Color.Transparent,
            0.6f to Color.Black.copy(alpha = 0.15f),
            1f to Color.Black,
            startY = 0f,
            endY = fadeHeight,
        )
        onDrawWithContent {
            drawContent()
            drawRect(brush, size = Size(size.width, fadeHeight), blendMode = BlendMode.DstIn)
        }
    }

@OptIn(FlowPreview::class)
@Composable
private fun ChatListNormal(
    innerPadding: PaddingValues,
    conversation: Conversation,
    projection: TimelineProjection,
    previewId: Uuid?,
    documents: MarkdownDocumentCache,
    state: LazyListState,
    scrollAnchor: ChatScrollAnchorState,
    loading: Boolean,
    compressing: Boolean,
    processingStatus: String? = null,
    settings: Settings,
    hazeState: HazeState,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onRegenerate: (UIMessage, String?) -> Unit,
    onContinue: (Uuid) -> Unit,
    onEdit: (UIMessage, String?, Set<Int>) -> Unit,
    onForkMessage: (UIMessage, String?) -> Unit,
    onDelete: (Uuid, String) -> Unit,
    onUpdateMessage: (MessageNode, String?) -> Unit,
    onRestoreAttachment: ((Uuid, Int, String?) -> Unit)?,
    onSetGoogleThoughtSignaturesIgnored: ((Uuid, Boolean) -> Unit)?,
    onClickSuggestion: (String) -> Unit,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)?,
    onClearTranslation: (UIMessage) -> Unit,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onDebugSendApproval: ((DebugCardDecision) -> Unit)? = null,
    onDebugSendCardShown: ((toolCallId: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    onSupplementalPromptChange: ((String?) -> Unit)? = null,
    selectionState: ChatSelectionState,
) {
    val scope = rememberCoroutineScope()
    val loadingState by rememberUpdatedState(loading)
    var isRecentScroll by remember(state) { mutableStateOf(false) }
    val indexMap = projection.indexMap
    val density = LocalDensity.current
    val activity = LocalActivity.current as? me.rerere.rikkahub.RouteActivity
    // 监听器只注册一次，设置和内边距要实时读：首次组合时设置可能还是 Settings.dummy()
    val currentDisplaySetting by rememberUpdatedState(settings.displaySetting)
    val currentInnerPadding by rememberUpdatedState(innerPadding)

    DisposableEffect(Unit) {
        val listener: (Boolean) -> Boolean = { isVolumeUp ->
            val displaySetting = currentDisplaySetting
            if (displaySetting.enableVolumeKeyScroll) {
                // 列表视口包含标题栏和输入区遮住的部分，翻页时只按可见区域计算
                val padding = currentInnerPadding
                val coveredPx = with(density) {
                    (padding.calculateTopPadding() + 32.dp + padding.calculateBottomPadding()).toPx()
                }
                val scrollAmount = (state.layoutInfo.viewportSize.height - coveredPx) *
                    displaySetting.volumeKeyScrollRatio
                scope.launch { state.scrollBy(if (isVolumeUp) -scrollAmount else scrollAmount) }
                true
            } else false
        }
        activity?.volumeKeyListeners?.add(listener)
        onDispose {
            activity?.volumeKeyListeners?.remove(listener)
        }
    }

    fun List<LazyListItemInfo>.isAtBottom(): Boolean {
        val lastItem = lastOrNull() ?: return false
        val inputBarHeight = with(density) { currentInnerPadding.calculateBottomPadding().toPx() }
        val lastPos = lastItem.offset + lastItem.size
        val inputPos = (state.layoutInfo.viewportEndOffset - inputBarHeight.roundToInt())
        return lastItem.key == ScrollBottomKey && lastPos <= inputPos
    }

    // 聊天选择
    val selectedItems = selectionState.selectedItems
    var showExportSheet by remember(conversation.id) { mutableStateOf(false) }

    // 自动跟随键盘滚动
    ImeLazyListAutoScroller(lazyListState = state, canScroll = scrollAnchor::allowsImeScroll)

    // 发送后用户消息置顶，最后一条消息把下面不够一屏的部分用空白补上
    val lastNodeMinHeight = scrollAnchor.rememberLastNodeMinHeight(
        listState = state,
        nodes = conversation.messageNodes,
        indexMap = indexMap,
        bottomKey = ScrollBottomKey,
    )

    val assistant = remember(
        settings.assistants,
        conversation.assistantId,
        conversation.config,
    ) {
        // 工作区等配置在会话开始后以会话上固定的为准
        settings.getAssistantById(conversation.assistantId)?.withConversation(conversation)
    }
    val continuation = remember(conversation, settings, loading, compressing) {
        if (loading || compressing) ReplyContinuation.NONE else conversation.continuation(settings.selectedSource(conversation))
    }
    val replyId = conversation.replyNode?.currentMessage?.id
    val committed = remember(conversation.messageNodes) { conversation.messageNodes.associateBy { it.id } }
    val selectable = remember(indexMap.nodeIds, committed, previewId) {
        indexMap.nodeIds.filter { id -> committed[id]?.let { it.currentMessage.id != previewId } == true }
    }
    LaunchedEffect(selectionState, selectable, selectionState.selectAllRequested) {
        if (selectable.isNotEmpty() || !selectionState.selectAllRequested) selectionState.reconcile(selectable)
    }
    // A selection request is asynchronous. Resolve the selected message in the *new* projection,
    // not the old footer index (which can now belong to a completely different turn).
    var branchTarget by remember(conversation.id) { mutableStateOf<Uuid?>(null) }
    val targetIndex = branchTarget?.let(indexMap::messageRange)?.first
    LaunchedEffect(branchTarget, targetIndex) {
        if (targetIndex != null) {
            scrollAnchor.pinned = false
            state.requestScrollToItem(targetIndex)
            branchTarget = null
        }
    }
    val interactions = remember(conversation.id) { ChatUiInteractionState() }
    LaunchedEffect(interactions, conversation.messageNodes, previewId) {
        interactions.retain(conversation.messageNodes, previewId)
    }
    val haptic = LocalHapticFeedback.current
    val latestProjection by rememberUpdatedState(projection)
    if (previewId != null && settings.displaySetting.enableMessageGenerationHapticEffect) {
        LaunchedEffect(previewId) {
            snapshotFlow { latestProjection }.debounce(50L).collect { timeline ->
                val range = timeline.indexMap.messageRange(previewId) ?: return@collect
                if (state.layoutInfo.visibleItemsInfo.any { it.index in range }) {
                    haptic.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize(),
    ) {
        // 停在底部时跟随输出；有置顶的用户消息时回复在它下面展开，不跟随
        LaunchedEffect(state) {
            var following = false
            snapshotFlow { state.layoutInfo to state.isScrollInProgress }.collect { (layout, scrolling) ->
                if (scrolling || scrollAnchor.nodeId != null) following = false
                else if (layout.visibleItemsInfo.isAtBottom()) following = true
                else if (following && loadingState && layout.totalItemsCount > 0) {
                    state.requestScrollToItem(layout.totalItemsCount - 1)
                } else following = false
            }
        }

        // 判断最近是否滚动
        LaunchedEffect(state.isScrollInProgress) {
            if (state.isScrollInProgress) {
                isRecentScroll = true
                delay(1500)
                isRecentScroll = false
            } else {
                delay(1500)
                isRecentScroll = false
            }
        }

        ChatFontProvider(displaySetting = settings.displaySetting) {
            SelectableContent {
                LazyColumn(
                    state = state,
                    cacheWindow = TimelineCacheWindow,
                    // 顶部留白放进 contentPadding，让消息可以滚动到透明标题栏下面
                    contentPadding = PaddingValues(16.dp) + PaddingValues(
                        top = innerPadding.calculateTopPadding(),
                        bottom = 32.dp + innerPadding.calculateBottomPadding(),
                    ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .topFadingEdge(innerPadding.calculateTopPadding() + 24.dp)
                        .hazeSource(state = hazeState),
                ) {
                    itemsIndexed(
                        items = projection.items,
                        key = { _, item -> item.key },
                        contentType = { _, item -> item.contentType },
                    ) { index, item ->
                        val range = checkNotNull(indexMap.nodeRange(item.nodeId))
                        val first = index == range.first
                        val last = index == range.last
                        val lastMessage = range.last == indexMap.lastItem
                        val message = projection.message(item)
                        val streaming = projection.isPreview(item)
                        // An older frame can still be mounted while the worker catches up with a switch,
                        // edit or preview. Never let that row act on a different committed message.
                        val stored = committed[item.nodeId]?.takeIf {
                            !streaming && previewId != item.messageId && it.currentMessage.id == item.messageId &&
                                projection.matchesCommitted(it.currentMessage)
                        }
                        val entry = if (stored != null && replyId == item.messageId) continuation else ReplyContinuation.NONE
                        val canDecide = entry == ReplyContinuation.APPROVAL
                        val selectableRow = selectionState.selecting && stored != null
                        val selected = selectableRow && item.nodeId in selectedItems
                        val topSpacing = timelineItemTopSpacing(index = index, firstInNode = first, item = item)
                        Column(
                            modifier = (if (index == indexMap.lastItem) Modifier.chatAnchorMinHeight(lastNodeMinHeight) else Modifier)
                                .renderMeasure(RenderPart.MESSAGE, message.parts.size, index, streaming, state)
                                .then(if (topSpacing > 0.dp) Modifier.padding(top = topSpacing) else Modifier),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().then(
                                        if (first && item.nodeId == scrollAnchor.nodeId) Modifier.chatAnchorMessage(scrollAnchor)
                                        else Modifier,
                                    ),
                                ) {
                                    if (selectableRow) {
                                        Box(Modifier.width(48.dp)) {
                                            if (first) Checkbox(checked = selected, onCheckedChange = null)
                                        }
                                    }
                                    val exposure = remember(state, item.key, onDebugSendCardShown) {
                                        onDebugSendCardShown?.let { report ->
                                            DebugCardExposure(
                                                itemVisible = { state.layoutInfo.visibleItemsInfo.any { it.key == item.key } },
                                                report = report,
                                            )
                                        }
                                    }
                                    val snapshot = conversation
                                    fun snapshotVersion(id: Uuid): String? =
                                        if (snapshot.messageNodes.firstOrNull()?.candidates == null) null
                                        else ContextHistory(snapshot).statusFor(id)?.version
                                    ChatMessage(
                                        item = item,
                                        first = first,
                                        last = last,
                                        documents = documents,
                                        interactions = interactions.message(item.messageId),
                                        message = message,
                                        committedStats = if (last && streaming) {
                                            committed[item.nodeId]?.currentMessage?.takeIf { it.id == item.messageId }
                                        } else message,
                                        actionNode = stored,
                                        model = if (first) message.headerModel() else null,
                                        continuation = entry,
                                        assistant = assistant,
                                        loading = streaming || loading && !compressing && lastMessage,
                                        onContinue = if (entry.canContinue) {
                                            { onContinue(item.messageId) }
                                        } else null,
                                        onRegenerate = { scope -> stored?.currentMessage?.let { onRegenerate(it, scope) } },
                                        captureRegenerateScope = { snapshot.regenerateScope(item.messageId) },
                                        onEdit = { version ->
                                            stored?.let {
                                                onEdit(it.currentMessage, version, it.currentMessage.supplementPartIndices)
                                            }
                                        },
                                        captureEditVersion = { snapshotVersion(item.messageId) },
                                        onFork = { prefix -> stored?.currentMessage?.let { onForkMessage(it, prefix) } },
                                        captureForkPrefix = { snapshot.prefixKey(item.messageId) },
                                        captureDeleteScope = { HistoryActionScopes(snapshot).truncation },
                                        onDelete = { scope -> if (stored != null) onDelete(item.messageId, scope) },
                                        onShare = {
                                            if (stored != null) selectionState.start(indexMap.through(item.nodeId).filter { it in selectable })
                                        },
                                        onUpdate = { selected ->
                                            if (stored != null) {
                                                branchTarget = selected.currentMessage.id
                                                onUpdateMessage(selected, snapshotVersion(stored.selectedId))
                                            }
                                        },
                                        onRestoreAttachment = onRestoreAttachment?.takeIf { stored != null }?.let { restore ->
                                            { partIndex -> restore(item.messageId, partIndex, snapshotVersion(item.messageId)) }
                                        },
                                        onSetGoogleThoughtSignaturesIgnored = onSetGoogleThoughtSignaturesIgnored
                                            ?.takeIf { !loading && stored != null }?.let { callback ->
                                                { ignored -> callback(item.messageId, ignored) }
                                            },
                                        isFavorite = stored?.isFavorite == true,
                                        onToggleFavorite = stored?.let { original -> onToggleFavorite?.let { toggle -> { toggle(original) } } },
                                        onTranslate = onTranslate.takeIf { stored != null },
                                        onClearTranslation = { if (stored != null) onClearTranslation(it) },
                                        onToolApproval = onToolApproval.takeIf { canDecide },
                                        onToolAnswer = onToolAnswer.takeIf { canDecide },
                                        onDebugSendApproval = onDebugSendApproval.takeIf { canDecide },
                                        exposure = exposure.takeIf { canDecide },
                                        lastMessage = lastMessage,
                                    )
                                }
                                if (selectableRow) {
                                    // Consume taps above the row, including links and edit actions. Each
                                    // fragment toggles the logical node; only its first row draws a check.
                                    Box(
                                        Modifier.matchParentSize()
                                            .background(if (selected) MaterialTheme.colorScheme.secondary.copy(alpha = 0.12f) else Color.Transparent)
                                            .toggleable(selected, role = Role.Checkbox) { selectionState.toggle(item.nodeId) },
                                    )
                                }
                            }
                            if (loading && index == indexMap.lastItem) {
                                ChatLoadingIndicator(processingStatus, Modifier.align(Alignment.CenterHorizontally))
                            }
                        }
                    }

                    if (!loading && conversation.config != null && onConversationSystemPromptChange != null) {
                        item(key = "ConversationSystemPrompt:${conversation.id}") {
                            Box(modifier = if (projection.items.isNotEmpty()) Modifier.padding(top = 4.dp) else Modifier) {
                                ConversationSystemPromptButton(
                                    customSystemPrompt = conversation.customSystemPrompt,
                                    active = conversation.activeCustomSystemPrompt != null,
                                    onSystemPromptChange = onConversationSystemPromptChange,
                                    supplementalPrompt = conversation.config?.projectPrompt,
                                    onSupplementalPromptChange = onSupplementalPromptChange,
                                )
                            }
                        }
                    }

                    // 还没有消息时没有地方放加载行，单独占一项
                    if (loading && projection.items.isEmpty()) {
                        item(LoadingIndicatorKey) {
                            ChatLoadingIndicator(processingStatus = processingStatus)
                        }
                    }

                    // 为了能正确滚动到这
                    item(ScrollBottomKey) {
                        Spacer(
                            Modifier
                                .fillMaxWidth()
                                .height(if (projection.items.isNotEmpty()) 8.dp else 4.dp)
                        )
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // 错误消息卡片
            ErrorCardsDisplay(
                errors = errors,
                onContinue = { id -> onContinue(id) },
                resumableId = replyId.takeIf { continuation.canContinue },
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(5f)
            )

            // 完成选择
            ChatSelectionToolbar(
                state = selectionState,
                allIds = selectable,
                onConfirm = {
                    selectionState.selecting = false
                    if (conversation.messageNodes.any { it.id in selectedItems }) {
                        showExportSheet = true
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = -(48).dp),
            )

            // 导出对话框
            ChatExportSheet(
                visible = showExportSheet,
                onDismissRequest = {
                    showExportSheet = false
                    selectedItems.clear()
                },
                conversation = conversation,
                selectedMessages = conversation.messageNodes.filter { it.id in selectedItems }
                    .map { it.currentMessage }
            )

            val captureProgress = LocalScrollCaptureInProgress.current

            // 消息快速跳转
            MessageJumper(
                show = isRecentScroll && !state.isScrollInProgress && settings.displaySetting.showMessageJumper && !captureProgress,
                onLeft = settings.displaySetting.messageJumperOnLeft,
                scope = scope,
                state = state,
                indexMap = indexMap,
            )

            // Suggestion
            if (conversation.chatSuggestions.isNotEmpty() && !captureProgress) {
                ChatSuggestionsRow(
                    conversation = conversation,
                    onClickSuggestion = onClickSuggestion,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }
    }
}

internal fun timelineItemTopSpacing(
    index: Int,
    firstInNode: Boolean,
    item: TimelineItem,
): Dp = when {
    index == 0 -> 0.dp
    firstInNode -> 12.dp
    item.continuesBubbleFromPrevious -> 0.dp
    else -> 4.dp
}

// 压缩时也用这一行，processingStatus 显示的是压缩中
@Composable
private fun ChatLoadingIndicator(processingStatus: String?, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ContainedLoadingIndicator(
            modifier = Modifier.size(28.dp)
        )
        AnimatedVisibility(
            visible = processingStatus != null,
        ) {
            Text(
                text = processingStatus ?: "",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
