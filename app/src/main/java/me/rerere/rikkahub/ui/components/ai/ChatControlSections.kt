package me.rerere.rikkahub.ui.components.ai

import me.rerere.rikkahub.data.ai.context.usageSummary
import me.rerere.rikkahub.service.Choice
import me.rerere.rikkahub.service.HostAccess
import me.rerere.rikkahub.service.hostAccess
import me.rerere.rikkahub.hostshell.HostPrivilegeManager
import me.rerere.rikkahub.BuildConfig
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastFilter
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.Clean
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Database02
import me.rerere.hugeicons.stroke.Files02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.McpServer
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Package
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.PaintBoard
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Video01
import me.rerere.hugeicons.stroke.Voice
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.subagent.childTarget
import me.rerere.rikkahub.data.ai.subagent.displayLabel
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.context.ContextHistory
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.AcpConfig
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Project
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.utils.formatBytes
import me.rerere.rikkahub.utils.formatNumber

@Composable
internal fun AddContentSection(
    provider: ProviderSetting?,
    attachmentPickerActions: ChatAttachmentPickerActions,
    onStartVoiceMode: (() -> Unit)?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.chat_control_section_add_content),
            style = MaterialTheme.typography.titleSmallEmphasized,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 4.dp),
        )
        AttachmentGrid(
            actions = buildList {
                add(AttachmentAction(HugeIcons.Camera01, R.string.take_picture, attachmentPickerActions.onTakePicture))
                add(AttachmentAction(HugeIcons.Image02, R.string.photo, attachmentPickerActions.onPickImage))
                add(AttachmentAction(HugeIcons.PaintBoard, R.string.sketch, attachmentPickerActions.onSketch))
                if (provider != null) {
                    add(AttachmentAction(HugeIcons.Video01, R.string.video, attachmentPickerActions.onPickVideo))
                    if (provider is ProviderSetting.Google) {
                        add(AttachmentAction(HugeIcons.MusicNote03, R.string.audio, attachmentPickerActions.onPickAudio))
                    }
                }
                add(AttachmentAction(HugeIcons.Files02, R.string.upload_file, attachmentPickerActions.onPickFile))
                onStartVoiceMode?.let { start ->
                    add(AttachmentAction(HugeIcons.Voice, R.string.chat_page_voice_title, start))
                }
            },
        )
    }
}

@Composable
internal fun ModelAndToolsSection(
    conversation: Conversation,
    assistant: Assistant,
    chatModel: Model?,
    settings: Settings,
    mcpManager: McpManager,
    onOpenSearch: () -> Unit,
    onOpenMcp: () -> Unit,
    onOpenExtensions: () -> Unit,
    onOpenLocalTools: () -> Unit,
) {
    val searchMode = searchModeOf(assistant.enableWebSearch, chatModel)
    val currentSearchService = settings.searchServices.getOrNull(settings.searchServiceSelected)
    val mcpStatus by mcpManager.syncingStatus.collectAsStateWithLifecycle()
    val mcpLoading = mcpStatus.values.any { it == McpStatus.Connecting }
    val enabledMcpCount = settings.mcpServers.fastFilter {
        it.commonOptions.enable && assistant.mcpServers.contains(it.id)
    }.size
    val extensionCount = assistant.quickMessageIds.size + assistant.enabledSkills.size

    CardGroup(title = { Text(stringResource(R.string.chat_control_section_model_tools)) }) {
        item(
            onClick = onOpenSearch,
            leadingContent = {
                if (searchMode == SearchMode.LOCAL && currentSearchService != null) {
                    AutoAIIcon(name = currentSearchService.displayName, modifier = Modifier.size(24.dp))
                } else {
                    Icon(HugeIcons.GlobalSearch, contentDescription = null)
                }
            },
            supportingContent = {
                Text(
                    text = when (searchMode) {
                        SearchMode.OFF -> stringResource(R.string.search_picker_status_off)
                        SearchMode.LOCAL -> currentSearchService?.displayName
                            ?: stringResource(R.string.search_picker_local_title)
                        SearchMode.BUILT_IN -> stringResource(R.string.search_picker_model_title)
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
        ) {
            Text(stringResource(R.string.use_web_search))
        }

        if (settings.mcpServers.isNotEmpty()) {
            item(
                onClick = onOpenMcp,
                leadingContent = {
                    if (mcpLoading) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(HugeIcons.McpServer, contentDescription = null)
                    }
                },
                trailingContent = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (enabledMcpCount > 0) CountBadge(count = enabledMcpCount)
                        Icon(HugeIcons.ArrowRight01, contentDescription = null)
                    }
                },
            ) {
                Text(stringResource(R.string.mcp_picker_title))
            }
        }

        item(
            onClick = onOpenExtensions,
            leadingContent = { Icon(HugeIcons.Package, contentDescription = null) },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (extensionCount > 0) CountBadge(count = extensionCount)
                    Icon(HugeIcons.ArrowRight01, contentDescription = null)
                }
            },
        ) {
            Text(stringResource(R.string.chat_control_skills_and_quick_messages))
        }

        item(
            onClick = onOpenLocalTools,
            leadingContent = { Icon(HugeIcons.Wrench01, contentDescription = null) },
            supportingContent = {
                val count = stringResource(R.string.chat_control_local_tools_active, assistant.localTools.size)
                if (conversation.config?.acp != null) {
                    Text(count)
                } else {
                    val label = if (assistant.localTools.none { it is LocalToolOption.Subagents }) {
                        stringResource(R.string.setting_provider_page_disabled)
                    } else {
                        settings.childTarget(conversation)?.displayLabel() ?: stringResource(R.string.chat_subagent_unavailable)
                    }
                    Text(count + " · " + stringResource(R.string.chat_subagent_control, label))
                }
            },
            trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
        ) {
            Text(stringResource(R.string.assistant_page_tab_local_tools))
        }
    }
}

@Composable
internal fun WorkEnvironmentSection(
    conversation: Conversation,
    assistant: Assistant,
    storedAssistant: Assistant,
    project: Project?,
    boundWorkspace: WorkspaceEntity?,
    showCwd: Boolean,
    showHostAccess: Boolean,
    acp: AcpConfig?,
    acpAvailable: Boolean,
    onOpenWorkspaceSelect: () -> Unit,
    onOpenWorkspaceDetail: (String) -> Unit,
    onOpenWorkspaceTerminal: (String) -> Unit,
    onOpenCwd: () -> Unit,
    onChoice: (Choice) -> Unit,
    onOpenAcpDialog: () -> Unit,
) {
    val backend = org.koin.compose.koinInject<HostPrivilegeManager>().backendState.collectAsState().value
    val workspaceSubtitle = when {
        boundWorkspace == null -> stringResource(R.string.assistant_page_workspace_unbound)
        project != null && project.workspaceId == assistant.workspaceId ->
            stringResource(R.string.chat_control_workspace_from_project, boundWorkspace.name, project.name)
        conversation.config != null && assistant.workspaceId != storedAssistant.workspaceId ->
            stringResource(R.string.chat_control_workspace_session_override, boundWorkspace.name)
        else -> boundWorkspace.name
    }
    CardGroup(title = { Text(stringResource(R.string.chat_control_section_environment)) }) {
        item(
            onClick = onOpenWorkspaceSelect,
            leadingContent = { Icon(HugeIcons.Codesandbox, contentDescription = null) },
            supportingContent = {
                Text(text = workspaceSubtitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (boundWorkspace != null) {
                        IconButton(onClick = { onOpenWorkspaceDetail(boundWorkspace.id) }) {
                            Icon(HugeIcons.Settings02, stringResource(R.string.workspace_detail))
                        }
                        if (boundWorkspace.supportsTerminal()) {
                            IconButton(onClick = { onOpenWorkspaceTerminal(boundWorkspace.id) }) {
                                Icon(HugeIcons.ComputerTerminal01, stringResource(R.string.workspace_terminal))
                            }
                        }
                    } else {
                        Icon(HugeIcons.ArrowRight01, contentDescription = null)
                    }
                }
            },
        ) {
            Text(stringResource(R.string.assistant_page_workspace))
        }

        if (showCwd && boundWorkspace != null) {
            item(
                onClick = onOpenCwd,
                leadingContent = { Icon(HugeIcons.Folder01, contentDescription = null) },
                trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
            ) {
                Text(
                    text = conversation.workspaceCwd ?: boundWorkspace.workspaceDir(),
                    maxLines = 1,
                    overflow = TextOverflow.StartEllipsis,
                )
            }
        }

        if ((showHostAccess && !BuildConfig.IS_PLAY_STORE) || conversation.workspaceHostAccess) {
            for (level in HostAccess.entries) {
                if (level != HostAccess.OFF && (!showHostAccess || BuildConfig.IS_PLAY_STORE)) continue
                item(onClick = { onChoice(Choice.Shield(level, assistant.workspaceId)) }) {
                    val label = when (level) {
                        HostAccess.OFF -> "关闭宿主访问"
                        HostAccess.PROBE -> "host-sh · 只读挂载 /sdcard"
                        HostAccess.SHELL -> "Android Shell · host-sh + 只读挂载 /sdcard · " + when {
                            backend.supportsUid0 -> "可请求 Root，仍需审批"
                            backend.isPrivileged -> "仅 Shell"
                            else -> "等待设备授权"
                        }
                    }
                    Text(if (level == conversation.hostAccess) "✓ $label" else label)
                }
            }
        }

        if (boundWorkspace != null || acp != null) {
            item(
                onClick = onOpenAcpDialog,
                leadingContent = { Icon(HugeIcons.ComputerTerminal01, contentDescription = null) },
                supportingContent = {
                    Text(
                        text = when {
                            !acpAvailable -> stringResource(R.string.chat_control_acp_unavailable)
                            acp == null -> stringResource(R.string.chat_control_acp_off)
                            acp.needsReset -> stringResource(R.string.chat_control_acp_needs_reset)
                            else -> stringResource(R.string.chat_control_acp_enabled)
                        },
                    )
                },
                trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
            ) {
                Text(stringResource(R.string.chat_control_acp_title))
            }
        }
    }
}

@Composable
internal fun ContextMaintenanceSection(
    conversation: Conversation,
    chatModel: Model?,
    attachmentStats: RequestAttachmentStats,
    onOpenOverview: (() -> Unit)?,
    onOpenContextPolicy: () -> Unit,
    onOpenCompress: () -> Unit,
    onOpenCompactAttachments: () -> Unit,
    onOpenTrimHistory: () -> Unit,
) {
    val window = androidx.compose.runtime.produceState<me.rerere.rikkahub.data.ai.context.ConversationUsage?>(
        null, conversation.messageNodes, conversation.contextState, chatModel?.contextLength,
    ) { value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
        conversation.usageSummary(chatModel?.contextLength)
    } }.value
    val contextTokens = window?.window
    val contextLength = window?.limit
    val estimate = attachmentStats.estimate
    val limitMb = chatModel?.requestSizeLimitMb ?: 0
    val trimStats = attachmentStats.trimStats

    CardGroup(title = { Text(stringResource(R.string.chat_control_section_context)) }) {
        item(
            onClick = onOpenOverview,
            leadingContent = { Icon(HugeIcons.Database02, contentDescription = null) },
            supportingContent = {
                Text(
                    text = buildList {
                        add(stringResource(R.string.chat_page_message_count, conversation.messageNodes.size))
                        add(
                            stringResource(
                                if (conversation.contextState.policy.enabled) R.string.chat_control_token_overview_auto_on
                                else R.string.chat_control_token_overview_auto_off,
                            ),
                        )
                    }.joinToString(" · "),
                )
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (contextTokens != null) {
                        Text(
                            text = (if (window.reported) "报告 " else "估算 ") + if (contextLength != null) {
                                "${contextTokens.formatNumber()} /${contextLength.formatNumber()}"
                            } else {
                                contextTokens.formatNumber()
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (contextTokens != null && contextLength != null) {
                        ContextUsageRing(fraction = contextTokens.toFloat() / contextLength)
                    }
                }
            },
        ) {
            Text(stringResource(R.string.chat_control_token_overview))
        }

        item(
            onClick = onOpenContextPolicy,
            leadingContent = { Icon(HugeIcons.Settings02, contentDescription = null) },
            trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
        ) {
            Text(stringResource(R.string.auto_trim_title))
        }

        item(
            onClick = onOpenCompress,
            leadingContent = { Icon(HugeIcons.Package01, contentDescription = null) },
            trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
        ) {
            Text(stringResource(R.string.chat_page_compress_context))
        }

        item(
            onClick = onOpenCompactAttachments,
            leadingContent = { Icon(HugeIcons.Files02, contentDescription = null) },
            supportingContent = estimate?.takeIf { it.attachmentCount > 0 }?.let {
                { Text(stringResource(R.string.chat_compact_attachments_count, it.attachmentCount, it.omittedCount)) }
            },
            trailingContent = estimate?.let {
                {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = if (limitMb > 0) "${it.bytes.formatBytes()} /${limitMb}MB" else it.bytes.formatBytes(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (limitMb > 0) {
                            ContextUsageRing(fraction = it.bytes.toFloat() / (limitMb.toFloat() * 1024f * 1024f))
                        }
                    }
                }
            },
        ) {
            Text(stringResource(R.string.chat_compact_attachments))
        }

        item(
            onClick = onOpenTrimHistory,
            leadingContent = { Icon(HugeIcons.Clean, contentDescription = null) },
            supportingContent = trimStats?.takeIf { it.totalCount > 0 }?.let {
                { Text(stringResource(R.string.chat_trim_history_count, it.totalCount, it.trimmedCount)) }
            },
            trailingContent = trimStats?.let {
                {
                    Text(
                        text = it.activeBytes.formatBytes(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
        ) {
            Text(stringResource(R.string.chat_trim_history))
        }
    }
}
