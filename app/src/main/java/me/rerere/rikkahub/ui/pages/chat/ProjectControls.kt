package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.FolderAdd
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Sorting01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.ConversationSortOrder
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.ConversationFilter
import me.rerere.rikkahub.data.model.Project
import me.rerere.rikkahub.data.model.ProjectScope
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.ui.components.RikkaConfirmDialog
import me.rerere.ui.toast.ToastType
import kotlin.uuid.Uuid

@Composable
internal fun DirectoryFilters(
    vm: ChatDrawerVM,
    filter: ConversationFilter,
    projects: List<Project>,
    settings: Settings,
) {
    val selected = projects.firstOrNull { it.id == filter.projectId }
    var editing by remember { mutableStateOf<Project?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Project?>(null) }
    val fallbackName = stringResource(R.string.assistant_page_default_assistant)
    val presets = remember(settings.assistants, fallbackName) {
        settings.assistants.associate { it.id to it.name.ifBlank { fallbackName } }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        LazyRow(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "all") {
                Choice(stringResource(R.string.chat_page_project_all), filter.scope == ProjectScope.All) {
                    vm.browser.select(ProjectScope.All)
                }
            }
            item(key = "unfiled") {
                Choice(stringResource(R.string.chat_page_folder_default), filter.scope == ProjectScope.Unfiled) {
                    vm.browser.select(ProjectScope.Unfiled)
                }
            }
            items(projects, key = { it.id.toString() }) { project ->
                Choice(project.name, filter.projectId == project.id) {
                    vm.browser.select(ProjectScope.InProject(project.id))
                }
            }
        }
        Box {
            var expanded by remember { mutableStateOf(false) }
            IconButton(onClick = { expanded = true }) {
                Icon(HugeIcons.Folder01, stringResource(R.string.more_options))
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_page_folder_add)) },
                    leadingIcon = { Icon(HugeIcons.FolderAdd, null) },
                    onClick = {
                        expanded = false
                        creating = true
                    },
                )
                if (selected != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_page_rename_folder)) },
                        leadingIcon = { Icon(HugeIcons.PencilEdit01, null) },
                        onClick = {
                            expanded = false
                            editing = selected
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_page_delete_folder)) },
                        leadingIcon = { Icon(HugeIcons.Delete01, null) },
                        onClick = {
                            expanded = false
                            deleting = selected
                        },
                    )
                }
            }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Options(
            defaultLabel = stringResource(R.string.chat_page_project_all_presets),
            options = presets,
            selected = filter.assistantId,
            modifier = Modifier.weight(1f),
            onSelect = vm.browser::selectPreset,
        )
        SortButton(settings.displaySetting.conversationSortOrder, vm::sortBy)
    }
    if (creating || editing != null) {
        val workspaces by vm.workspaces.collectAsStateWithLifecycle()
        ProjectEditor(
            project = editing,
            presets = presets,
            workspaces = workspaces,
            onSave = { vm.saveProject(it, create = creating) },
            onDismiss = {
                creating = false
                editing = null
            },
        )
    }
    deleting?.let { project ->
        val toaster = LocalToaster.current
        val context = LocalContext.current
        RikkaConfirmDialog(
            show = true,
            title = stringResource(R.string.chat_page_delete_folder),
            confirmText = stringResource(R.string.delete),
            dismissText = stringResource(R.string.cancel),
            onConfirm = {
                if (vm.deleteProject(project.id)) deleting = null
                else toaster.show(context.getString(R.string.chat_page_delete_folder_generating), type = ToastType.Warning)
            },
            onDismiss = { deleting = null },
        ) { Text(stringResource(R.string.chat_page_delete_folder_confirm, project.name)) }
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(label, Modifier.widthIn(max = 160.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
    )
}

@Composable
private fun Options(
    defaultLabel: String,
    options: Map<Uuid, String>,
    selected: Uuid?,
    modifier: Modifier = Modifier,
    onSelect: (Uuid?) -> Unit,
) {
    LazyRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 8.dp),
    ) {
        item(key = "default") { Choice(defaultLabel, selected == null) { onSelect(null) } }
        items(options.keys.toList(), key = { it.toString() }) { id ->
            Choice(options.getValue(id), selected == id) { onSelect(id) }
        }
    }
}

@Composable
private fun ProjectEditor(
    project: Project?,
    presets: Map<Uuid, String>,
    workspaces: Map<Uuid, String>,
    onSave: (Project) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(project?.id) { mutableStateOf(project ?: Project(name = "")) }
    var showError by remember(project?.id) { mutableStateOf(false) }
    RikkaConfirmDialog(
        show = true,
        title = stringResource(if (project == null) R.string.chat_page_create_folder else R.string.chat_page_rename_folder),
        confirmText = stringResource(R.string.chat_page_save),
        dismissText = stringResource(R.string.cancel),
        onDismiss = onDismiss,
        onConfirm = {
            if (draft.name.isBlank()) showError = true
            else {
                onSave(draft)
                onDismiss()
            }
        },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.chat_page_project_defaults_hint), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                value = draft.name,
                onValueChange = { draft = draft.copy(name = it) },
                label = { Text(stringResource(R.string.chat_page_folder_name)) },
                singleLine = true,
                isError = showError && draft.name.isBlank(),
                modifier = Modifier.fillMaxWidth(),
            )
            CardGroup {
                formItem(headlineContent = { Text(stringResource(R.string.assistant_page_workspace)) }) {
                    Options(stringResource(R.string.chat_page_project_follow_preset), workspaces, draft.workspaceId) {
                        draft = draft.copy(workspaceId = it)
                    }
                }
                formItem(headlineContent = { Text(stringResource(R.string.assistant_page_default_assistant)) }) {
                    Options(stringResource(R.string.chat_page_project_last_used), presets, draft.defaultAssistantId) {
                        draft = draft.copy(defaultAssistantId = it)
                    }
                }
            }
            OutlinedTextField(
                value = draft.systemPrompt.orEmpty(),
                onValueChange = { draft = draft.copy(systemPrompt = it) },
                label = { Text(stringResource(R.string.chat_page_project_prompt)) },
                minLines = 2,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
internal fun ProjectMoveDialog(
    projects: List<Project>,
    initialId: Uuid?,
    onMove: (Uuid?) -> Unit,
    onDismiss: () -> Unit,
) {
    var selected by remember(initialId) { mutableStateOf(initialId) }
    RikkaConfirmDialog(
        show = true,
        title = stringResource(R.string.chat_page_move_to_folder),
        confirmText = stringResource(R.string.assistant_page_confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = { if (selected != initialId) onMove(selected) else onDismiss() },
        onDismiss = onDismiss,
    ) {
        CardGroup(modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
            item(
                onClick = { selected = null },
                trailingContent = { if (selected == null) Icon(HugeIcons.Tick01, null) },
            ) { Text(stringResource(R.string.chat_page_remove_from_folder)) }
            projects.forEach { project ->
                item(
                    onClick = { selected = project.id },
                    trailingContent = { if (selected == project.id) Icon(HugeIcons.Tick01, null) },
                ) { Text(project.name) }
            }
        }
    }
}

@Composable
private fun SortButton(order: ConversationSortOrder, onChange: (ConversationSortOrder) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(HugeIcons.Sorting01, stringResource(R.string.chat_page_sort_conversations))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            ConversationSortOrder.entries.forEach { option ->
                val label = when (option) {
                    ConversationSortOrder.UPDATE_TIME -> R.string.chat_page_sort_by_update_time
                    ConversationSortOrder.CREATE_TIME -> R.string.chat_page_sort_by_create_time
                }
                DropdownMenuItem(
                    text = { Text(stringResource(label)) },
                    trailingIcon = { if (option == order) Icon(HugeIcons.Tick01, null, Modifier.size(20.dp)) },
                    onClick = {
                        expanded = false
                        if (option != order) onChange(option)
                    },
                )
            }
        }
    }
}
