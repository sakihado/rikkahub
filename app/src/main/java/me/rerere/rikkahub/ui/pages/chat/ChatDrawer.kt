package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.ImageToVideo
import me.rerere.hugeicons.stroke.InLove
import me.rerere.hugeicons.stroke.LanguageCircle
import me.rerere.hugeicons.stroke.LookTop
import me.rerere.hugeicons.stroke.MessageAdd01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.ui.components.ui.BackupReminderCard
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.Greeting
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.utils.navigateToChatPage

@Composable
fun ChatDrawerContent(
    navController: Navigator,
    settings: Settings,
    current: Conversation,
    onCloseDrawer: () -> Unit = {},
) {
    val directory = directoryViewModel()
    val toaster = LocalToaster.current
    val archived = stringResource(R.string.conversation_archived)
    val failed = stringResource(R.string.conversation_archive_failed)
    val state = rememberLazyListState(directory.scrollIndex, directory.scrollOffset)
    LaunchedEffect(state) {
        snapshotFlow { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
            .collect { (index, offset) -> directory.saveScrollPosition(index, offset) }
    }
    val assistant = settings.getAssistantOf(current)
    val scrollHeader = LocalWindowInfo.current.containerDpSize.height < 720.dp
    val header: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BackupReminderCard(settings = settings, onClick = { navController.navigate(Screen.Backup) })
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val name = settings.displaySetting.userNickname.ifBlank { stringResource(R.string.user_default_name) }
                UIAvatar(
                    name = name,
                    value = settings.displaySetting.userAvatar,
                    onClick = { navController.navigate(Screen.Profile) },
                    modifier = Modifier.size(48.dp),
                )
                Column(Modifier.weight(1f).clickable { navController.navigate(Screen.Profile) }) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.titleMediumEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Greeting(style = MaterialTheme.typography.labelMedium)
                }
            }
            CardGroup {
                item(
                    onClick = { navController.navigate(Screen.History) },
                    leadingContent = { Icon(HugeIcons.TransactionHistory, null) },
                    trailingContent = {
                        IconButton(onClick = { navController.navigate(Screen.MessageSearch) }) {
                            Icon(HugeIcons.Search01, stringResource(R.string.chat_page_search_chats))
                        }
                    },
                ) { Text(stringResource(R.string.chat_page_history)) }
                item(
                    onClick = { navController.navigate(Screen.MediaCreationSessions) },
                    leadingContent = { Icon(HugeIcons.ImageToVideo, null) },
                ) { Text(stringResource(R.string.media_creation_title)) }
                item(
                    onClick = { navController.navigate(Screen.Translator) },
                    leadingContent = { Icon(HugeIcons.LanguageCircle, null) },
                ) { Text(stringResource(R.string.chat_page_menu_ai_translator)) }
            }
        }
    }
    ModalDrawerSheet(modifier = Modifier.width(320.dp)) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!scrollHeader) header()
            ConversationDirectory(
                vm = directory,
                settings = settings,
                selectedId = current.id,
                listState = state,
                modifier = Modifier.fillMaxWidth().weight(1f),
                header = if (scrollHeader) header else null,
                compact = true,
                onClick = { id ->
                    if (id == current.id) onCloseDrawer() else navigateToChatPage(navController, id)
                },
                removal = DirectoryRemoval.Archive,
                onRemove = { id ->
                    directory.setArchived(id, archived = true) { success ->
                        toaster.show(if (success) archived else failed)
                        if (success && id == current.id && navController.currentChat?.id == id.toString()) {
                            navController.newDirectoryChat(directory.browser.filter.value)
                        }
                    }
                },
            )
            if (assistant.enableMemory) {
                val running by remember(assistant.id, assistant.useGlobalMemory) {
                    directory.memoryDreaming(assistant)
                }.collectAsStateWithLifecycle(initialValue = false)
                if (running) {
                    CardGroup {
                        item(
                            onClick = { navController.navigate(Screen.AssistantMemory(assistant.id.toString())) },
                            leadingContent = { ContainedLoadingIndicator(Modifier.size(24.dp)) },
                        ) { Text(stringResource(R.string.memory_dreaming)) }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { navController.navigate(Screen.Assistant) }) {
                    Icon(HugeIcons.LookTop, stringResource(R.string.assistant_page_title))
                }
                IconButton(onClick = { navController.navigate(Screen.Favorite) }) {
                    Icon(HugeIcons.InLove, stringResource(R.string.favorite_page_title))
                }
                FilledTonalIconButton(onClick = { navController.newDirectoryChat(directory.browser.filter.value) }) {
                    Icon(HugeIcons.MessageAdd01, stringResource(R.string.chat_page_new_conversation))
                }
                IconButton(onClick = { navController.navigate(Screen.Stats) }) {
                    Icon(HugeIcons.ChartColumn, stringResource(R.string.stats_page_title))
                }
                IconButton(onClick = { navController.navigate(Screen.Setting) }) {
                    Icon(HugeIcons.Settings03, stringResource(R.string.settings))
                }
            }
        }
    }
}
