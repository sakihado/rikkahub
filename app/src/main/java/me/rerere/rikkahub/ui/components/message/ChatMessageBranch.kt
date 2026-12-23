package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.ui.components.CompactIconButton

@Composable
fun ChatMessageBranchSelector(
    node: MessageNode,
    modifier: Modifier = Modifier,
    onUpdate: (MessageNode) -> Unit,
) {
    if (node.messages.size <= 1) return
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CompactIconButton(
            icon = HugeIcons.ArrowLeft01,
            contentDescription = stringResource(R.string.chat_message_previous_branch),
            enabled = node.selectIndex > 0,
            onClick = { onUpdate(node.copy(selectIndex = node.selectIndex - 1)) },
        )
        Text(
            text = "${node.selectIndex + 1}/${node.messages.size}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        CompactIconButton(
            icon = HugeIcons.ArrowRight01,
            contentDescription = stringResource(R.string.chat_message_next_branch),
            enabled = node.selectIndex < node.messages.lastIndex,
            onClick = { onUpdate(node.copy(selectIndex = node.selectIndex + 1)) },
        )
    }
}
