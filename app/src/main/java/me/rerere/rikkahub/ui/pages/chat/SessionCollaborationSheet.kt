package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.InputOrigin
import me.rerere.rikkahub.data.model.selectedCandidate
import me.rerere.rikkahub.service.CollaborationEndpoint
import me.rerere.rikkahub.service.CollaborationPeer
import me.rerere.rikkahub.service.CollaborationProposal
import me.rerere.rikkahub.service.CollaborationSnapshot
import me.rerere.rikkahub.service.WorkPhase
import me.rerere.rikkahub.service.WorkStop
import me.rerere.rikkahub.service.WorkView
import me.rerere.rikkahub.service.collaborationHistory
import me.rerere.rikkahub.ui.components.ai.SheetHeader
import me.rerere.ui.components.RikkaConfirmDialog
import kotlin.uuid.Uuid

private fun Uuid.short() = toString().take(8)

/** Only user gestures call the control port. Saved UI state is never a grant or a pending command. */
@Composable
internal fun SessionCollaborationSheet(
    vm: ChatVM,
    chat: Conversation,
    snapshot: CollaborationSnapshot,
    execution: Uuid?,
    onDismiss: () -> Unit,
    onOpen: (CollaborationPeer) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val rows by vm.collaborationDirectory.collectAsStateWithLifecycle(initialValue = null)
    val directory = rows.orEmpty()
    val titles = remember(directory) { directory.associate { it.id to it.title } }
    val fallback = stringResource(R.string.chat_page_new_chat)
    fun name(id: Uuid) = "${titles[id].orEmpty().ifBlank { fallback }} · ${id.short()}"
    val grant = snapshot.grant
    val history = remember(chat.messageNodes) { chat.collaborationHistory() }
    val query = history.query(snapshot)
    var receipts by remember(query) { mutableStateOf(emptyList<WorkView>()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var stops by remember { mutableStateOf(emptyList<WorkStop>()) }
    var preview by remember { mutableStateOf<CollaborationProposal?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(emptyList<Uuid>()) }
    var objective by remember { mutableStateOf("") }
    var limit by remember { mutableStateOf("4") }
    var wakes by remember { mutableStateOf("8") }
    var search by remember { mutableStateOf("") }

    LaunchedEffect(query) {
        try {
            receipts = vm.collaborationReceipts(query)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = R.string.collaboration_lookup_failed
        }
    }
    fun act(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = R.string.collaboration_failed
            } finally {
                busy = false
            }
        }
    }
    fun open(id: Uuid, candidate: Uuid?) = act {
        val peer = vm.collaborationPeer(id, candidate)
        if (peer == null) error = R.string.collaboration_lookup_failed else onOpen(peer)
    }
    val records = remember(history, snapshot, receipts) { history.records(snapshot, receipts) }
    // Show only this side's own material, not a fetched transcript of the peer.
    val localText = remember(chat.messageNodes) {
        chat.messageNodes.mapNotNull { node ->
            val input = node.selectedCandidate?.originals?.singleOrNull() as? HistoryInput ?: return@mapNotNull null
            val order = when (val origin = input.origin) {
                is InputOrigin.Report -> origin.assignment
                is InputOrigin.Assignment -> origin
                else -> return@mapNotNull null
            }
            order to input.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        }.toMap()
    }
    ModalBottomSheet(
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        onDismissRequest = onDismiss,
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.85f).padding(horizontal = 16.dp)) {
            SheetHeader(stringResource(R.string.collaboration_title), actions = {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
            })
            error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            if (choosing && grant == null) {
                val targets = selected.mapIndexed { index, id ->
                    (if (index < 25) ('B' + index).toString() else "T${index + 1}") to id
                }.toMap()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.back)) }
                    Button(enabled = !busy && selected.isNotEmpty() && objective.isNotBlank() &&
                        limit.toIntOrNull() in 1..99 && wakes.toIntOrNull() in 1..99,
                        onClick = {
                            act {
                                val proposal = vm.prepareCollaboration(targets, objective.trim(), limit.toInt(), wakes.toInt())
                                if (proposal.source.tools) preview = proposal else error = R.string.collaboration_no_tools
                            }
                        }) { Text(stringResource(R.string.collaboration_preview, selected.size)) }
                }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { Text(stringResource(R.string.collaboration_pick_hint), style = MaterialTheme.typography.bodySmall) }
                    item {
                        OutlinedTextField(objective, { objective = it }, Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.collaboration_objective)) }, maxLines = 5)
                    }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(limit, { limit = it.filter(Char::isDigit).take(2) }, Modifier.weight(1f),
                                label = { Text(stringResource(R.string.collaboration_limit)) }, singleLine = true)
                            OutlinedTextField(wakes, { wakes = it.filter(Char::isDigit).take(2) }, Modifier.weight(1f),
                                label = { Text(stringResource(R.string.collaboration_wakes)) }, singleLine = true)
                        }
                    }
                    item {
                        OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.collaboration_search)) }, singleLine = true)
                    }
                    if (directory.none { it.id != chat.id }) item { Text(stringResource(R.string.collaboration_empty)) }
                    items(directory.filter { it.id != chat.id && name(it.id).contains(search.trim(), true) }, key = { it.id.toString() }) { row ->
                        val alias = targets.entries.firstOrNull { it.value == row.id }?.key
                        Row(Modifier.fillMaxWidth().toggleable(alias != null, enabled = !busy) {
                            selected = if (it) selected + row.id else selected - row.id
                        }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = alias != null, onCheckedChange = null)
                            Text(listOfNotNull(alias, name(row.id)).joinToString(" · "), Modifier.padding(start = 12.dp),
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            } else LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (grant == null) item {
                    Text(name(chat.id), style = MaterialTheme.typography.titleSmall)
                    if (chat.messageNodes.isEmpty() && chat.id !in titles) {
                        Text(stringResource(R.string.collaboration_blank_hint))
                        Button(onClick = { act { vm.saveEmptyConversation() } }, enabled = !busy && rows != null) {
                            Text(stringResource(R.string.collaboration_save_blank))
                        }
                    } else {
                        Text(stringResource(R.string.collaboration_inactive))
                        Button(onClick = { choosing = true; error = null }, enabled = !busy) {
                            Text(stringResource(R.string.collaboration_pick))
                        }
                    }
                } else {
                    val proposal = grant.proposal
                    item {
                        Text(proposal.objective, style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.collaboration_quota, grant.dispatched, proposal.limit, grant.woken, proposal.wakeLimit))
                        if (!grant.scheduling || grant.dispatched >= proposal.limit || grant.woken >= proposal.wakeLimit) {
                            Text(stringResource(R.string.collaboration_limited), color = MaterialTheme.colorScheme.error)
                        }
                        grant.issues.forEach { Text(it, color = MaterialTheme.colorScheme.error) }
                        TextButton(onClick = { stops = vm.collaboration.revoke(chat.id, grant.id) }) {
                            Text(stringResource(R.string.collaboration_revoke))
                        }
                        Endpoint("A", name(chat.id), proposal.source)
                    }
                    items(proposal.targets.entries.toList()) { (alias, endpoint) ->
                        Endpoint(alias, name(endpoint.id), endpoint)
                        if (endpoint.id in grant.unavailable) Text(stringResource(R.string.collaboration_lookup_failed))
                        else TextButton(onClick = { open(endpoint.id, null) }) { Text(stringResource(R.string.collaboration_open)) }
                    }
                }
                item {
                    Text(stringResource(R.string.collaboration_stop_hint), style = MaterialTheme.typography.bodySmall)
                    if (execution != null) TextButton(onClick = { vm.stopGeneration(execution) }) {
                        Text(stringResource(R.string.collaboration_stop_turn))
                    }
                }
                items(records) { work ->
                    HorizontalDivider()
                    val order = work.order
                    val outgoing = order.sender == chat.id
                    val report = history.reports.firstOrNull { it.assignment == order }
                    Text("${name(order.sender)} → ${name(order.receiver)}", style = MaterialTheme.typography.titleSmall)
                    Text("#${order.call.short()} · ${stringResource(work.phase.label())}", color = MaterialTheme.colorScheme.primary)
                    localText[order]?.let { Text(it, maxLines = 6, overflow = TextOverflow.Ellipsis) }
                    Row {
                        TextButton(onClick = {
                            if (outgoing) open(order.receiver, report?.result?.reply ?: order.call)
                            else open(order.sender, order.reply)
                        }) { Text(stringResource(if (outgoing) R.string.collaboration_target else R.string.collaboration_source)) }
                        if (snapshot.work.any { it.order == order && it.canEnd }) TextButton(onClick = { stops = vm.collaboration.end(order) }) {
                            Text(stringResource(R.string.collaboration_end))
                        }
                    }
                }
                items(history.outgoing.filter { it.rejected }) { site ->
                    Text("#${site.call.short()} · ${stringResource(R.string.collaboration_not_accepted)}")
                }
                items(query.outgoing.filterNot { site -> records.any { site.matches(it.order) } }) { site ->
                    Text("#${site.call.short()} · ${stringResource(R.string.collaboration_unknown)}")
                }
            }
        }
    }
    preview?.let { proposal ->
        RikkaConfirmDialog(true, stringResource(R.string.collaboration_confirm), stringResource(R.string.collaboration_allow),
            stringResource(R.string.cancel), onConfirm = {
                preview = null
                act {
                    vm.confirmCollaboration(proposal)
                    choosing = false
                    selected = emptyList()
                    objective = ""
                }
            }, onDismiss = { preview = null }, confirmEnabled = !busy && grant == null) {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(proposal.objective, style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.collaboration_quota, 0, proposal.limit, 0, proposal.wakeLimit))
                Endpoint("A", name(chat.id), proposal.source)
                proposal.targets.forEach { (alias, endpoint) -> Endpoint(alias, name(endpoint.id), endpoint) }
                Text(stringResource(R.string.collaboration_consent))
            }
        }
    }
    stops.firstOrNull()?.let { target ->
        RikkaConfirmDialog(true, stringResource(R.string.collaboration_stop_work), stringResource(R.string.collaboration_stop_work),
            stringResource(R.string.collaboration_keep), onConfirm = {
                stops = stops.drop(1)
                act { if (!vm.collaboration.stopConfirmed(target)) error = R.string.collaboration_stale }
            }, onDismiss = { stops = stops.drop(1) }, confirmEnabled = !busy) {
            Text(stringResource(R.string.collaboration_stop_confirm, name(target.receiver)))
        }
    }
}

@Composable
private fun Endpoint(alias: String, name: String, endpoint: CollaborationEndpoint) {
    val detail = listOfNotNull(
        endpoint.model, endpoint.ocr?.let { "OCR · $it" },
        endpoint.workspaceId?.let { stringResource(R.string.collaboration_workspace, "${endpoint.files?.name.orEmpty()} · ${it.short()}") },
        if (endpoint.host) stringResource(R.string.collaboration_host) else null,
        endpoint.search?.let { stringResource(R.string.collaboration_search_enabled, it) },
        endpoint.servers.takeIf(String::isNotBlank)?.let { "MCP · $it" },
        if (!endpoint.tools) stringResource(R.string.collaboration_text_only) else null,
        if (endpoint.tools && endpoint.approvals.isNotEmpty()) {
            stringResource(R.string.collaboration_approvals, endpoint.approvals.joinToString())
        } else null,
    )
    Text("$alias · $name", style = MaterialTheme.typography.titleSmall)
    Text(detail.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
}

private fun WorkPhase.label() = when (this) {
    WorkPhase.SUBMITTING -> R.string.collaboration_submitting
    WorkPhase.ACCEPTED -> R.string.collaboration_accepted
    WorkPhase.WORKING -> R.string.collaboration_working
    WorkPhase.APPROVAL -> R.string.collaboration_approval
    WorkPhase.WAITING -> R.string.collaboration_waiting
    WorkPhase.RETURNING -> R.string.collaboration_returning
    WorkPhase.REPORTED -> R.string.collaboration_reported
    WorkPhase.ENDED -> R.string.collaboration_ended
    WorkPhase.UNCONFIRMED -> R.string.collaboration_unknown
    WorkPhase.VERIFY -> R.string.collaboration_verify
}
