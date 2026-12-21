package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DebugGrantDialog(
    target: String,
    detail: String,
    confirmingAction: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: (DebugGrantOptions) -> Unit,
) {
    var minutes by remember { mutableIntStateOf(30) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_debug_enable)) },
        text = {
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
        },
        confirmButton = {
            Button(onClick = { onConfirm(DebugGrantOptions(minutes)) }) {
                Text(stringResource(if (!confirmingAction) R.string.chat_debug_start else R.string.chat_debug_start_send))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
