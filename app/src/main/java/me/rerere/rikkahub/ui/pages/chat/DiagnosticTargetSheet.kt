package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import me.rerere.rikkahub.service.DEBUG_MAX_SENDS
import me.rerere.rikkahub.service.DebugGrantTarget
import me.rerere.rikkahub.ui.components.message.DebugGrantDialog
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.ui.components.ai.SheetHeader
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

@Composable
internal fun DiagnosticTargetSheet(vm: ChatVM, settings: Settings, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var candidates by remember(vm) { mutableStateOf<List<Conversation>?>(null) }
    var authorized by remember(vm) { mutableStateOf(vm.diagnosticTargets()) }
    var selected by remember { mutableStateOf<Uuid?>(null) }
    var query by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf<Uuid?>(null) }
    var failed by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    val leases by vm.debugLeases.collectAsStateWithLifecycle(initialValue = emptyMap())
    var confirmation by remember(vm) { mutableStateOf<DebugGrantTarget?>(null) }
    val now by produceState(SystemClock.elapsedRealtime(), leases) {
        while (leases.isNotEmpty()) {
            value = SystemClock.elapsedRealtime()
            delay(10_000)
        }
    }
    fun update(id: Uuid, action: suspend () -> Unit) {
        if (busy != null) return
        busy = id
        failed = false
        scope.launch {
            try {
                action()
                authorized = vm.diagnosticTargets()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = null
            }
        }
    }
    val assistants = remember(settings.assistants) { settings.assistants.associateBy { it.id } }
    val fallback = stringResource(R.string.assistant_page_default_assistant)
    val untitled = stringResource(R.string.chat_page_new_chat)
    fun assistantName(id: Uuid) = assistants[id]?.name?.ifBlank { fallback } ?: fallback
    LaunchedEffect(vm) {
        try {
            candidates = vm.loadDiagnosticCandidates()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
            candidates = emptyList()
        }
    }
    val groups = remember(candidates) { candidates.orEmpty().groupBy { it.assistantId } }
    val home = selected == null && query.isBlank()
    val matches = remember(candidates, selected, query, authorized, assistants) {
        val term = query.trim()
        candidates.orEmpty().filter { c ->
            if (home) c.id in authorized else (selected == null || c.assistantId == selected) &&
                (c.title.ifBlank { untitled }.contains(term, true) || assistantName(c.assistantId).contains(term, true))
        }.sortedByDescending { it.id in authorized }
    }
    LaunchedEffect(selected, query) { list.scrollToItem(0) }
    val date = remember { DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()) }
    val shape = RoundedCornerShape(18.dp)
    confirmation?.let { target ->
        val snapshot = target.snapshot
        DebugGrantDialog(
            target = stringResource(R.string.chat_message_debug_send_target, snapshot.title.ifBlank { untitled }, snapshot.shortId),
            detail = listOfNotNull(snapshot.model, snapshot.workspace).joinToString(" · "),
            onDismiss = { confirmation = null },
            onConfirm = { options ->
                confirmation = null
                update(snapshot.conversationId) { failed = !vm.startContinuous(target, options) }
            },
        )
    }
    ModalBottomSheet(
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        onDismissRequest = onDismiss,
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.85f).padding(horizontal = 16.dp)) {
            SheetHeader(
                title = selected?.let { assistantName(it) } ?: stringResource(R.string.chat_page_diagnostic_target_title),
                navigationIcon = if (selected != null) {
                    {
                        IconButton(onClick = { selected = null; query = "" }) {
                            Icon(HugeIcons.ArrowLeft01, stringResource(R.string.back))
                        }
                    }
                } else null,
                actions = {
                    IconButton(onClick = onDismiss) { Icon(HugeIcons.Cancel01, stringResource(R.string.update_card_close)) }
                },
            )
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.chat_page_diagnostic_search)) },
                leadingIcon = { Icon(HugeIcons.Search01, null) },
                trailingIcon = if (query.isNotEmpty()) {
                    { IconButton(onClick = { query = "" }) { Icon(HugeIcons.Cancel01, stringResource(R.string.skills_page_clear_search)) } }
                } else null,
                singleLine = true,
                shape = RoundedCornerShape(28.dp),
            )
            if (failed) Text(stringResource(R.string.chat_page_diagnostic_error), color = MaterialTheme.colorScheme.error)
            LazyColumn(
                state = list,
                modifier = Modifier.weight(1f).padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                item {
                    Text(stringResource(R.string.chat_page_diagnostic_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(8.dp))
                }
                if (candidates == null) item { CircularProgressIndicator(Modifier.padding(16.dp)) }
                else if (matches.isEmpty() && (!home || groups.isEmpty())) item {
                    Text(stringResource(R.string.chat_page_diagnostic_target_empty), modifier = Modifier.padding(12.dp))
                }
                if (home && matches.isNotEmpty()) item { SectionTitle(stringResource(R.string.chat_page_diagnostic_active)) }
                items(matches, key = { it.id.toString() }) { chat ->
                    val shortId = authorized[chat.id]
                    val model = settings.getChatModelOf(chat)?.displayName
                    val subtitle = listOfNotNull(shortId, if (selected == null) assistantName(chat.assistantId) else null,
                        model, date.format(chat.updateAt)).joinToString(" · ")
                    val container = if (shortId != null) MaterialTheme.colorScheme.secondaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerHigh
                    Surface(shape = shape, color = container) {
                        Column {
                            ListItem(
                                colors = ListItemDefaults.colors(containerColor = container),
                                headlineContent = { Text(chat.title.ifBlank { untitled }, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                                supportingContent = { Text(subtitle, style = MaterialTheme.typography.bodySmall) },
                                trailingContent = {
                                    TextButton(enabled = busy == null, onClick = {
                                        update(chat.id) {
                                            if (shortId != null) vm.revokeDiagnostic(chat.id) else failed = !vm.authorizeDiagnostic(chat.id)
                                        }
                                    }) {
                                        Text(stringResource(if (shortId == null) R.string.chat_page_diagnostic_target_select else R.string.chat_page_diagnostic_target_revoke))
                                    }
                                },
                            )
                            if (shortId != null) {
                                val lease = leases[chat.id]?.takeIf { now < it.deadline }
                                Row(
                                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(stringResource(R.string.chat_debug_mode), style = MaterialTheme.typography.titleSmall)
                                        val info = if (lease == null) stringResource(R.string.chat_debug_manual) else {
                                            val remaining = ((lease.deadline - now + 59_999L) / 60_000).toInt()
                                            val access = stringResource(if (lease.allowReplies) R.string.chat_debug_allow_replies else R.string.chat_debug_status_only)
                                            stringResource(R.string.chat_debug_remaining, remaining, DEBUG_MAX_SENDS - lease.sends.size, access)
                                        }
                                        Text(info, style = MaterialTheme.typography.bodySmall)
                                    }
                                    Switch(
                                        checked = lease != null,
                                        enabled = busy == null,
                                        onCheckedChange = { enable ->
                                            if (enable) update(chat.id) {
                                                confirmation = vm.prepareDebugGrant(chat.id)
                                                failed = confirmation == null
                                            } else vm.stopContinuous(chat.id)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                if (home && groups.isNotEmpty()) {
                    item { SectionTitle(stringResource(R.string.chat_page_diagnostic_assistants)) }
                    items(groups.keys.toList(), key = { "assistant-$it" }) { id ->
                        val name = assistantName(id)
                        val assistant = assistants[id]
                        ListItem(
                            modifier = Modifier.clip(shape).clickable { selected = id },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            leadingContent = { if (assistant != null) UIAvatar(name = name, value = assistant.avatar) },
                            headlineContent = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text(stringResource(R.string.chat_page_diagnostic_count, groups.getValue(id).size)) },
                            trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 8.dp, top = 12.dp, bottom = 4.dp))
}
