package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.InboxState
import me.rerere.rikkahub.service.QueuedMessage
import kotlin.uuid.Uuid

@Composable
internal fun ChatStatusStrip(
    messageQueue: InboxState,
    onRemoveQueuedMessage: (Uuid) -> Unit,
    onBeginEditQueuedMessage: (Uuid) -> QueuedMessage?,
    onFinishEditQueuedMessage: (Uuid, List<UIMessagePart>, (Boolean) -> Unit) -> Unit,
    onCancelEditQueuedMessage: (Uuid) -> Unit,
    onResumeMessageQueue: () -> Unit,
    runningBackgroundTasks: Int,
    onShowBackgroundTasks: () -> Unit,
    workspaceHostAccess: Boolean,
    hasBoundWorkspace: Boolean,
    onDisableWorkspaceHostAccess: () -> Unit,
    acpLabel: String?,
    onOpenControlCenter: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val showHostAccess = workspaceHostAccess && hasBoundWorkspace
    val showRunningTasks = runningBackgroundTasks > 0
    val hasPills = acpLabel != null || showRunningTasks || showHostAccess
    if (!hasPills && messageQueue.items.isEmpty()) return

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MessageQueuePanel(
            state = messageQueue,
            onRemove = onRemoveQueuedMessage,
            onBeginEdit = onBeginEditQueuedMessage,
            onFinishEdit = onFinishEditQueuedMessage,
            onCancelEdit = onCancelEditQueuedMessage,
            onResume = onResumeMessageQueue,
        )
        if (hasPills) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (acpLabel != null) {
                    Surface(
                        onClick = onOpenControlCenter,
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                    ) {
                        Text(
                            text = acpLabel,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (showRunningTasks) {
                    Surface(
                        onClick = onShowBackgroundTasks,
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.ComputerTerminal01,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            Text(
                                text = stringResource(R.string.background_tasks_running, runningBackgroundTasks),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (showHostAccess) {
                    Surface(
                        onClick = onDisableWorkspaceHostAccess,
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.chat_host_access_chip),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Icon(
                                imageVector = HugeIcons.Cancel01,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
            }
        }
    }
}
