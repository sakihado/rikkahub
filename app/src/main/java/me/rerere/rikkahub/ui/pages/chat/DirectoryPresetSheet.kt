package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.isActive
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ConversationSummary
import me.rerere.rikkahub.ui.components.ai.PresetPickerPage

@Composable
internal fun DirectoryPresetSheet(
    vm: ChatDrawerVM,
    conversation: ConversationSummary,
    presets: List<Assistant>,
    onDismiss: () -> Unit,
) {
    val id = conversation.id
    val scope = rememberCoroutineScope()
    var target by remember(id) { mutableStateOf<ChatDrawerVM.PresetTarget?>(null) }
    var failure by remember(id) { mutableStateOf<Throwable?>(null) }
    var pending by remember(id) { mutableStateOf(false) }
    LaunchedEffect(vm, id) {
        vm.presetTarget(id).catch { failure = it }.collect { target = it }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        val title = conversation.title.ifBlank { stringResource(R.string.chat_page_new_message) }
        Text(
            text = "${stringResource(R.string.chat_page_switch_preset)} · $title",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 16.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (pending) LinearProgressIndicator(Modifier.fillMaxWidth())
        failure?.let {
            Text(it.message ?: it.toString(), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        }
        if (target != null || failure == null) {
            PresetPickerPage(
                currentId = target?.assistantId ?: conversation.assistantId,
                presets = presets,
                repair = target?.repair == true,
                canSwitch = target?.canSwitch,
                onPreset = { action, result ->
                    if (!pending) {
                        failure = null
                        pending = true
                        vm.preset(id, action) { outcome ->
                            if (scope.isActive) {
                                pending = false
                                outcome.fold(result) { failure = it }
                            }
                        }
                    }
                },
                onBack = onDismiss,
            )
        }
    }
}
