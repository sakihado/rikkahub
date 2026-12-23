package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.DEBUG_MAX_ACTIONS
import me.rerere.rikkahub.service.DEBUG_PER_MINUTE
import me.rerere.rikkahub.service.DebugGrantOptions
import me.rerere.ui.components.RikkaConfirmDialog

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DebugGrantDialog(
    target: String,
    detail: String,
    confirmingAction: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: (DebugGrantOptions) -> Unit,
) {
    var minutes by remember(target) { mutableIntStateOf(30) }
    RikkaConfirmDialog(
        show = true,
        title = stringResource(R.string.chat_debug_enable),
        confirmText = stringResource(if (confirmingAction) R.string.chat_debug_start_send else R.string.chat_debug_start),
        dismissText = stringResource(R.string.cancel),
        onConfirm = { onConfirm(DebugGrantOptions(minutes)) },
        onDismiss = onDismiss,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(target, style = MaterialTheme.typography.titleMedium)
            if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.chat_debug_consent))
            Text(stringResource(R.string.chat_debug_duration), style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(15, 30, 60).forEach { duration ->
                    FilterChip(
                        selected = minutes == duration,
                        onClick = { minutes = duration },
                        label = { Text(stringResource(R.string.chat_debug_minutes, duration)) },
                    )
                }
            }
            Text(
                stringResource(R.string.chat_debug_limits, DEBUG_MAX_ACTIONS, DEBUG_PER_MINUTE),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
