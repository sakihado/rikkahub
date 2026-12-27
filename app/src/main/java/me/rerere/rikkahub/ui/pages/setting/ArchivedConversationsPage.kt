package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.ConversationSummary
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.chat.directoryViewModel
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.toLocalDateTime
import me.rerere.ui.components.RikkaConfirmDialog

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArchivedConversationsPage() {
    val vm = directoryViewModel()
    val rows = vm.archivedConversations.collectAsLazyPagingItems()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val untitled = stringResource(R.string.favorite_page_untitled_conversation)
    val deleteLabel = stringResource(R.string.conversation_delete_permanently)
    val toaster = LocalToaster.current
    val failed = stringResource(R.string.conversation_archive_failed)
    val report: (Boolean) -> Unit = { success -> if (!success) toaster.show(failed) }
    var pendingDelete by remember { mutableStateOf<ConversationSummary?>(null) }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.archived_conversations)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
    ) { padding ->
        LazyColumn(contentPadding = padding) {
            if (rows.itemCount == 0 && rows.loadState.refresh is LoadState.NotLoading) {
                item { Text(stringResource(R.string.archived_conversations_empty), Modifier.padding(16.dp)) }
            }
            items(rows.itemCount, key = rows.itemKey { it.id.toString() }) { index ->
                val row = rows[index] ?: return@items
                ListItem(
                    supportingContent = {
                        Column {
                            if (row.preview.isNotBlank()) {
                                Text(row.preview, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Text(row.updateAt.toLocalDateTime(), style = MaterialTheme.typography.labelSmall)
                        }
                    },
                    trailingContent = {
                        Row {
                            TextButton(onClick = { vm.setArchived(row.id, archived = false, onResult = report) }) {
                                Text(stringResource(R.string.conversation_restore))
                            }
                            IconButton(onClick = { pendingDelete = row }) {
                                Icon(HugeIcons.Delete01, deleteLabel, tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    },
                ) {
                    Text(row.title.ifBlank { untitled }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (rows.loadState.hasError) {
                item {
                    TextButton(onClick = rows::retry) { Text(stringResource(R.string.chat_page_notice_retry)) }
                }
            }
        }
    }
    pendingDelete?.let { target ->
        RikkaConfirmDialog(
            show = true,
            title = deleteLabel,
            confirmText = deleteLabel,
            dismissText = stringResource(R.string.cancel),
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                vm.deleteArchived(target.id, report)
            },
        ) {
            Text(stringResource(R.string.conversation_delete_permanently_confirm, target.title.ifBlank { untitled }))
        }
    }
}
