package me.rerere.rikkahub.ui.pages.chat

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.LoadState
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemContentType
import androidx.paging.compose.itemKey
import androidx.paging.insertSeparators
import androidx.paging.map
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArchiveArrowDown
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.LookTop
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.ConversationSortOrder
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.ConversationSummary
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.utils.toLocalString
import me.rerere.ui.components.RikkaConfirmDialog
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.uuid.Uuid

sealed class ConversationListItem {
    data class DateHeader(
        val date: LocalDate,
        val label: String,
        val sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ) : ConversationListItem()
    data object PinnedHeader : ConversationListItem()
    data class Item(
        val conversation: ConversationSummary
    ) : ConversationListItem()
}

/** 会话在列表里归入哪一天：按创建时间排序时以创建日期分组，否则以更新日期分组 */
fun ConversationSummary.sortDate(sortOrder: ConversationSortOrder): LocalDate {
    val instant = when (sortOrder) {
        ConversationSortOrder.UPDATE_TIME -> updateAt
        ConversationSortOrder.CREATE_TIME -> createAt
    }
    return instant.atZone(ZoneId.systemDefault()).toLocalDate()
}

/** 日期分组标题：今天、昨天，更早的显示日期（跨年时带年份） */
fun Context.conversationDateLabel(date: LocalDate): String {
    val today = LocalDate.now()
    return when (date) {
        today -> getString(R.string.chat_page_today)
        today.minusDays(1) -> getString(R.string.chat_page_yesterday)
        else -> date.toLocalString(date.year != today.year)
    }
}

/** 给按「置顶优先、再按时间」排好序的会话插入置顶标题和日期分组标题 */
fun PagingData<ConversationSummary>.withConversationHeaders(
    sortOrder: ConversationSortOrder,
    dateLabel: (LocalDate) -> String,
): PagingData<ConversationListItem> = map { ConversationListItem.Item(it) }
    .insertSeparators<ConversationListItem.Item, ConversationListItem> { before, after ->
        when {
            after == null -> null
            after.conversation.isPinned -> {
                if (before == null) ConversationListItem.PinnedHeader else null
            }

            else -> {
                val afterDate = after.conversation.sortDate(sortOrder)
                val sameGroup = before != null &&
                    !before.conversation.isPinned &&
                    before.conversation.sortDate(sortOrder) == afterDate
                if (sameGroup) {
                    null
                } else {
                    ConversationListItem.DateHeader(
                        date = afterDate,
                        label = dateLabel(afterDate),
                        sortOrder = sortOrder,
                    )
                }
            }
        }
    }

internal enum class DirectoryRemoval { Archive, Delete }

@Composable
internal fun ConversationDirectory(
    vm: ChatDrawerVM,
    settings: Settings,
    selectedId: Uuid?,
    listState: LazyListState,
    onClick: (Uuid) -> Unit,
    removal: DirectoryRemoval,
    onRemove: (Uuid) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(),
    header: (@Composable () -> Unit)? = null,
    compact: Boolean = false,
) {
    val filter by vm.browser.filter.collectAsStateWithLifecycle()
    val projects by vm.projects.collectAsStateWithLifecycle()
    val generatingIds by vm.generatingIds.collectAsStateWithLifecycle()
    val conversations = vm.conversations.collectAsLazyPagingItems()
    val order = settings.displaySetting.conversationSortOrder
    var previousScope by remember(listState) { mutableStateOf(filter to order) }
    LaunchedEffect(filter, order) {
        if (previousScope != (filter to order)) {
            previousScope = filter to order
            listState.scrollToItem(0)
        }
    }
    var switchingPreset by remember { mutableStateOf<ConversationSummary?>(null) }
    var pendingDelete by remember { mutableStateOf<Uuid?>(null) }
    var moving by remember { mutableStateOf<Pair<Uuid, Uuid?>?>(null) }
    val controls: @Composable () -> Unit = {
        DirectoryFilters(vm, filter, projects, settings)
    }
    Column(modifier) {
        if (header == null) controls()
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            contentPadding = contentPadding,
        ) {
            // On short screens let the whole header scroll instead of starving the list.
            if (header != null) {
                item(key = "directory_header", contentType = "header") {
                    Column {
                        header()
                        controls()
                    }
                }
            }
            if (conversations.itemCount == 0 && conversations.loadState.refresh is LoadState.NotLoading) {
                item(key = "empty", contentType = "empty") {
                    Text(
                        stringResource(R.string.chat_page_no_conversations),
                        style = MaterialTheme.typography.titleSmallEmphasized,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            items(
                count = conversations.itemCount,
                key = conversations.itemKey { item ->
                    when (item) {
                        is ConversationListItem.DateHeader -> "date_${item.sortOrder}_${item.date}"
                        is ConversationListItem.PinnedHeader -> "pinned_header"
                        is ConversationListItem.Item -> item.conversation.id.toString()
                    }
                },
                contentType = conversations.itemContentType { it::class },
            ) { index ->
                when (val item = conversations[index]) {
                    is ConversationListItem.PinnedHeader -> GroupHeader(
                        label = stringResource(R.string.pinned_chats),
                        icon = HugeIcons.Pin,
                        first = index == 0,
                        modifier = Modifier.animateItem(),
                    )

                    is ConversationListItem.DateHeader -> GroupHeader(
                        label = item.label,
                        first = index == 0,
                        modifier = Modifier.animateItem(),
                    )

                    is ConversationListItem.Item -> {
                        ConversationRow(
                            conversation = item.conversation,
                            settings = settings,
                            generating = item.conversation.id in generatingIds,
                            selected = item.conversation.id == selectedId,
                            compact = compact,
                            onClick = { onClick(item.conversation.id) },
                            onTogglePinned = { vm.togglePinned(item.conversation.id) },
                            onRegenerateTitle = { vm.regenerateTitle(item.conversation.id) },
                            onMove = { moving = item.conversation.id to item.conversation.folderId },
                            onSwitchPreset = { switchingPreset = item.conversation },
                            removal = removal,
                            onRemove = {
                                when (removal) {
                                    DirectoryRemoval.Archive -> onRemove(item.conversation.id)
                                    DirectoryRemoval.Delete -> pendingDelete = item.conversation.id
                                }
                            },
                            modifier = Modifier.animateItem(),
                        )
                    }

                    null -> Unit
                }
            }
        }
    }
    switchingPreset?.let { target ->
        DirectoryPresetSheet(
            vm = vm,
            conversation = target,
            presets = settings.assistants,
            onDismiss = { switchingPreset = null },
        )
    }
    moving?.let { (id, source) ->
        ProjectMoveDialog(
            initialId = source,
            projects = projects,
            onMove = { target ->
                vm.move(id, target)
                moving = null
            },
            onDismiss = { moving = null },
        )
    }
    pendingDelete?.let { id ->
        RikkaConfirmDialog(
            show = true,
            title = stringResource(R.string.confirm_delete),
            confirmText = stringResource(R.string.delete),
            dismissText = stringResource(R.string.cancel),
            onConfirm = {
                pendingDelete = null
                onRemove(id)
            },
            onDismiss = { pendingDelete = null },
        ) { Text(stringResource(R.string.chat_page_delete_conversation_confirm)) }
    }
}

@Composable
private fun GroupHeader(
    label: String,
    first: Boolean,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    Row(
        modifier = modifier.padding(start = 16.dp, top = if (first) 4.dp else 16.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ConversationRow(
    conversation: ConversationSummary,
    compact: Boolean,
    settings: Settings,
    generating: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onTogglePinned: () -> Unit,
    onRegenerateTitle: () -> Unit,
    onMove: () -> Unit,
    onSwitchPreset: () -> Unit,
    removal: DirectoryRemoval,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focus = LocalFocusManager.current
    var showMenu by remember(conversation.id) { mutableStateOf(false) }
    val assistant = settings.getAssistantById(conversation.assistantId)
    val assistantName = assistant?.name?.ifBlank { null }
        ?: stringResource(R.string.assistant_page_default_assistant)

    Box(modifier = modifier) {
        ListItem(
            selected = selected,
            onClick = onClick,
            onLongClick = {
                focus.clearFocus(force = true)
                showMenu = true
            },
            colors = ListItemDefaults.colors(
                containerColor = Color.Transparent,
                selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
            ),
            leadingContent = {
                // 正在回复时头像会变成旋转的饼干形状
                UIAvatar(
                    name = assistantName,
                    value = assistant?.avatar ?: Avatar.Dummy,
                    loading = generating,
                    // 头像自己会吃掉点击，转发给整行
                    onClick = onClick,
                    modifier = Modifier.size(if (compact) 32.dp else 48.dp),
                )
            },
            supportingContent = {
                // 「助手名: 最后一条消息」；正在回复时消息换成提示，还没有消息时只显示助手名
                val nameColor = MaterialTheme.colorScheme.onSurface
                val generatingColor = MaterialTheme.colorScheme.primary
                val replyingText = stringResource(R.string.home_page_replying)
                val text = remember(assistantName, conversation.preview, generating, replyingText, nameColor, generatingColor) {
                    buildAnnotatedString {
                        val message = if (generating) replyingText else conversation.preview
                        if (message.isEmpty()) {
                            append(assistantName)
                            return@buildAnnotatedString
                        }
                        withStyle(SpanStyle(color = nameColor, fontWeight = FontWeight.Medium)) {
                            append(assistantName)
                            append(": ")
                        }
                        if (generating) {
                            withStyle(SpanStyle(color = generatingColor)) { append(message) }
                        } else {
                            append(message)
                        }
                    }
                }
                Text(
                    text = text,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            trailingContent = if (compact) null else ({
                Text(
                    // 和分组依据保持一致：按创建时间排序时显示创建时间
                    text = when (settings.displaySetting.conversationSortOrder) {
                        ConversationSortOrder.CREATE_TIME -> conversation.createAt
                        ConversationSortOrder.UPDATE_TIME -> conversation.updateAt
                    }.toConversationTime(conversation.isPinned),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }),
        ) {
            Text(
                text = conversation.title.ifBlank { stringResource(R.string.chat_page_new_message) },
                style = if (compact) MaterialTheme.typography.titleSmallEmphasized
                    else MaterialTheme.typography.titleMediumEmphasized,
                // 正在回复的会话加粗，相当于 IM 里的未读
                fontWeight = if (generating) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        ConversationMenu(
            expanded = showMenu,
            pinned = conversation.isPinned,
            onDismiss = { showMenu = false },
            onTogglePinned = onTogglePinned,
            onRegenerateTitle = onRegenerateTitle,
            onMove = onMove,
            onSwitchPreset = onSwitchPreset,
            removal = removal,
            onRemove = onRemove,
        )
    }
}

@Composable
private fun ConversationMenu(
    expanded: Boolean,
    pinned: Boolean,
    onDismiss: () -> Unit,
    onTogglePinned: () -> Unit,
    onRegenerateTitle: () -> Unit,
    onMove: () -> Unit,
    onSwitchPreset: () -> Unit,
    removal: DirectoryRemoval,
    onRemove: () -> Unit,
) {
    DropdownMenuPopup(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuGroup(shapes = MenuDefaults.groupShape(index = 0, count = 2)) {
            DropdownMenuItem(
                text = { Text(stringResource(if (pinned) R.string.unpin_chat else R.string.pin_chat)) },
                leadingIcon = { Icon(if (pinned) HugeIcons.PinOff else HugeIcons.Pin, null) },
                shape = MenuDefaults.itemShape(index = 0, count = 4).shape,
                onClick = {
                    onDismiss()
                    onTogglePinned()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_page_regenerate_title)) },
                leadingIcon = { Icon(HugeIcons.Refresh01, null) },
                shape = MenuDefaults.itemShape(index = 1, count = 4).shape,
                onClick = {
                    onDismiss()
                    onRegenerateTitle()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_page_move_to_folder)) },
                leadingIcon = { Icon(HugeIcons.Folder01, null) },
                shape = MenuDefaults.itemShape(index = 2, count = 4).shape,
                onClick = {
                    onDismiss()
                    onMove()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_page_switch_preset)) },
                leadingIcon = { Icon(HugeIcons.LookTop, null) },
                shape = MenuDefaults.itemShape(index = 3, count = 4).shape,
                onClick = {
                    onDismiss()
                    onSwitchPreset()
                },
            )
        }
        Spacer(Modifier.height(MenuDefaults.GroupSpacing))
        DropdownMenuGroup(shapes = MenuDefaults.groupShape(index = 1, count = 2)) {
            val archive = removal == DirectoryRemoval.Archive
            val errorColor = MaterialTheme.colorScheme.error
            DropdownMenuItem(
                text = { Text(stringResource(if (archive) R.string.conversation_archive else R.string.chat_page_delete)) },
                leadingIcon = { Icon(if (archive) HugeIcons.ArchiveArrowDown else HugeIcons.Delete01, null) },
                shape = MenuDefaults.itemShape(index = 0, count = 1).shape,
                colors = if (archive) MenuDefaults.itemColors() else MenuDefaults.itemColors(
                    textColor = errorColor, leadingIconColor = errorColor,
                ),
                onClick = {
                    onDismiss()
                    onRemove()
                },
            )
        }
    }
}

// 日期分组里日期已经在标题上了，行尾只显示时间；置顶分组不按日期分，不是今天的显示日期
private fun Instant.toConversationTime(pinned: Boolean): String {
    val dateTime = atZone(ZoneId.systemDefault())
    val date = dateTime.toLocalDate()
    val today = LocalDate.now()
    return if (pinned && date != today) {
        date.toLocalString(includeYear = date.year != today.year)
    } else {
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(Locale.getDefault()).format(dateTime)
    }
}
