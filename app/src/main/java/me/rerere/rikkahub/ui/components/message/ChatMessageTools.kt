package me.rerere.rikkahub.ui.components.message

import me.rerere.ui.diagnostics.RenderDiagnostics
import me.rerere.ui.diagnostics.RenderPart
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import me.rerere.rikkahub.service.DebugCardDecision
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.service.DebugGrantOptions
import me.rerere.rikkahub.service.ChatDiagnostics
import org.koin.compose.koinInject
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.isHistoryTrimmed
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.BubbleChatQuestion
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Notification01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.service.debugExecutionTools
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.components.message.tools.DefaultToolPreview
import me.rerere.rikkahub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkahub.ui.components.message.tools.ToolUIRegistry
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.components.ui.ChainOfThoughtScope
import me.rerere.ai.ui.ServerToolStatus
import kotlinx.serialization.json.JsonNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.hugeicons.stroke.AlertCircle
import me.rerere.rikkahub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkahub.ui.components.ui.StepContentBlock
import me.rerere.rikkahub.ui.components.ui.stepIconTint
import me.rerere.rikkahub.ui.components.ui.stepLabelColor
import me.rerere.rikkahub.ui.components.ui.stepLabelMaxLines
import me.rerere.rikkahub.ui.components.ui.stepLabelTextStyle
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.labelResource
import me.rerere.ui.components.CompactIconButton
import me.rerere.ui.components.RikkaConfirmDialog
import me.rerere.ui.components.DotLoading
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

@Composable
fun ChainOfThoughtScope.ChatMessageServerToolStep(
    tool: UIMessagePart.ServerTool,
    active: Boolean = false,
    onRestoreTrimmed: (() -> Unit)? = null,
) {
    val loading = active && !tool.isFinished
    val trimmed = tool.isHistoryTrimmed()
    val failed = tool.status == ServerToolStatus.FAILED
    ControlledChainOfThoughtStep(
        expanded = false,
        onExpandedChange = {},
        icon = {
            if (loading) {
                DotLoading(size = 10.dp)
            } else {
                Icon(
                    imageVector = if (failed) HugeIcons.AlertCircle else HugeIcons.Tools,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = stepIconTint(failed = failed),
                )
            }
        },
        label = {
            Text(
                text = if (!active && !tool.isFinished) "${stringResource(R.string.agent_unknown)} · ${tool.toolName}"
                    else stringResource(R.string.chat_message_tool_call_generic, tool.toolName),
                style = stepLabelTextStyle,
                color = stepLabelColor(failed = failed),
                modifier = Modifier.shimmer(isLoading = loading),
                maxLines = stepLabelMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        },
        extra = if (trimmed) {
            { TrimmedHistoryBadge(onClick = onRestoreTrimmed) }
        } else if (onRestoreTrimmed != null && !loading) {
            { ToolContextButton(onRestoreTrimmed) }
        } else {
            null
        },
    )
}

/** 发给模型的运行时通知，例如后台命令结束；展开后显示发给模型的原文 */
@Composable
internal fun ChainOfThoughtScope.ChatMessageNoticeStep(
    notice: UIMessagePart.Notice,
    interaction: ChatUiInteractionState.Toggle,
) {
    ControlledChainOfThoughtStep(
        expanded = interaction.expanded,
        onExpandedChange = { interaction.expanded = it },
        icon = {
            Icon(
                imageVector = HugeIcons.Notification01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = stepIconTint(),
            )
        },
        label = {
            Text(
                text = notice.title,
                style = stepLabelTextStyle,
                color = stepLabelColor(),
                maxLines = stepLabelMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        },
        content = {
            StepContentBlock {
                Text(
                    text = notice.text,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

@Composable
internal fun ChainOfThoughtScope.ChatMessageToolStep(
    interaction: ChatUiInteractionState.Tool,
    tool: UIMessagePart.Tool,
    parent: UIMessage,
    partIndex: Int,
    loading: Boolean = false,
    assistant: Assistant? = null,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onDebugSendApproval: ((DebugCardDecision) -> Unit)? = null,
    exposure: DebugCardExposure? = null,
    onRestoreTrimmed: (() -> Unit)? = null,
) {
    val task = rememberSubagentTask(parent, partIndex, tool, interaction.showResult)
    val activeTask = task != null && task.status in setOf(
        me.rerere.rikkahub.data.ai.subagent.TaskStatus.WAITING_APPROVAL,
        me.rerere.rikkahub.data.ai.subagent.TaskStatus.QUEUED,
        me.rerere.rikkahub.data.ai.subagent.TaskStatus.RUNNING,
        me.rerere.rikkahub.data.ai.subagent.TaskStatus.STOPPING,
        me.rerere.rikkahub.data.ai.subagent.TaskStatus.SETTLING,
    )
    // Retired calls are evidence, not a live question, diagnostic proposal or task.
    if (!activeTask && (tool.retired || tool.isInterrupted || (tool.outcomeUnknown && !tool.isPending && !loading))) {
        val status = stringResource(tool.labelResource)
        ControlledChainOfThoughtStep(
            expanded = interaction.expanded == true,
            onExpandedChange = { interaction.expanded = it },
            icon = { Icon(HugeIcons.AlertCircle, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.tertiary) },
            label = { Text("$status · ${tool.toolName}", style = stepLabelTextStyle) },
            content = {
                StepContentBlock {
                    Text(tool.input, style = MaterialTheme.typography.bodySmall)
                    (tool.approvalState as? ToolApprovalState.Answered)?.let { Text(it.answer) }
                    (tool.approvalState as? ToolApprovalState.Denied)?.let { Text(it.reason) }
                }
            },
        )
        return
    }
    if (tool.isLocallyOwned && tool.toolName in debugExecutionTools) {
        DebugSendRequestToolStep(
            tool = tool,
            loading = loading,
            onApproval = onDebugSendApproval,
            exposure = exposure,
            interaction = interaction,
        )
        return
    }
    // ask_user 是交互式问答流程, 不走注册式渲染框架
    if (tool.isLocallyOwned && tool.toolName == ASK_USER_TOOL_NAME) {
        AskUserToolStep(interaction = interaction, tool = tool, loading = loading, onToolAnswer = onToolAnswer)
        return
    }

    val renderer = remember(tool.toolName) { ToolUIRegistry.resolve(tool.toolName) }
    val outputJson = remember(tool, task != null) {
        if (task == null && tool.isExecuted) {
            val recording = RenderDiagnostics.active
            val start = if (recording != null) System.nanoTime() else 0L
            val result = runCatching {
                JsonInstant.parseToJsonElement(
                    tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                )
            }.getOrNull()
            recording?.finish(RenderPart.TOOL_JSON, start, recording.nextInstance(), tool.output.size)
            result
        } else {
            null
        }
    }
    // 输出不是 JSON (例如超长被截断后只剩文本预览) 时, 定制渲染器读不到任何字段, 详情改用默认渲染展示原文
    val outputUnparsable = tool.isExecuted && outputJson == null
    val context = remember(tool, loading, assistant) {
        ToolUIContext(
            tool = tool,
            arguments = tool.inputAsJson(),
            content = if (tool.isExecuted) outputJson ?: JsonObject(emptyMap()) else null,
            loading = loading,
            assistant = assistant,
        )
    }

    val isPending = if (task != null) task.status == me.rerere.rikkahub.data.ai.subagent.TaskStatus.WAITING_APPROVAL else tool.isPending
    var showDenyDialog by remember(interaction, isPending) { mutableStateOf(false) }
    val isDenied = tool.approvalState is ToolApprovalState.Denied
    val isTrimmed = tool.isHistoryTrimmed()
    // 默认仅对待审批步骤展开，常规已完成步骤保持紧凑单行进度轨迹，点击行看详情或点按展开
    val expanded = interaction.expanded ?: isPending
    // 执行出错（含被拒绝）时输出是带 error 字段的 JSON，见 AgentLoop 的 errorOutput
    val remoteStatus = if (tool.owner == me.rerere.ai.ui.ToolExecutionOwner.ACP_REMOTE_AGENT) {
        (tool.metadata?.get("status") as? JsonPrimitive)?.contentOrNull
    } else null
    val failed = task?.hasProblem == true || isDenied || remoteStatus == "failed" || outputJson?.jsonObjectOrNull?.get("error").let { it != null && it !is JsonNull }
    val images = tool.output.filterIsInstance<UIMessagePart.Image>()
    val duration = rememberToolDuration(tool, loading && task == null)
    val showDuration = duration != null && duration >= 100.milliseconds

    // 摘要由注册的渲染器决定; 图片输出与拒绝原因为所有工具通用
    val hasExtraContent = task != null || renderer.hasSummary(context) || isDenied || images.isNotEmpty()
    // 行点击固定用来打开详情，没有地方切换展开，文本样式下普通摘要就一直收起；
    // 但等待审批（要看清批准的是什么）、被拒绝（拒绝原因）、有图片输出时必须直接显示
    val alwaysShowContent = task != null || isPending || isDenied || images.isNotEmpty()

    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = { interaction.expanded = it },
        contentVisible = expanded || alwaysShowContent,
        highlighted = isPending,
        icon = {
            if (loading) {
                DotLoading(
                    size = 10.dp
                )
            } else {
                Icon(
                    imageVector = if (failed) {
                        HugeIcons.AlertCircle
                    } else {
                        renderer.icon(context)
                    },
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = stepIconTint(failed = failed),
                )
            }
        },
        label = {
            Text(
                text = task?.title() ?: if (remoteStatus == null) renderer.title(context) else "$remoteStatus · ${tool.toolName}",
                style = stepLabelTextStyle,
                color = stepLabelColor(failed = failed),
                modifier = Modifier.shimmer(isLoading = loading),
                maxLines = stepLabelMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        },
        extra = if (isPending && tool.outcomeUnknown) null else if (isPending && onToolApproval != null) {
            {
                ApprovalActions(
                    onReject = { showDenyDialog = true },
                    onApprove = { onToolApproval(tool.approvalId, true, "") },
                )
            }
        } else if (task?.canStop == true) {
            { StopSubagentButton(task) }
        } else if (isTrimmed || showDuration || (tool.isExecuted && onRestoreTrimmed != null)) {
            {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (isTrimmed) {
                        TrimmedHistoryBadge(onClick = onRestoreTrimmed)
                    } else if (onRestoreTrimmed != null && tool.isExecuted) {
                        ToolContextButton(onRestoreTrimmed)
                    }
                    if (showDuration) {
                        Text(
                            text = duration.toString(DurationUnit.SECONDS, 1),
                            style = MaterialTheme.typography.labelSmall,
                            color = stepLabelColor(),
                            modifier = Modifier.shimmer(isLoading = loading),
                        )
                    }
                }
            }
        } else {
            null
        },
        onClick = { interaction.showResult = true },
        content = if (hasExtraContent) {
            {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (task != null) SubagentSummary(task, isPending) else renderer.Summary(context)
                    if (images.isNotEmpty()) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.wrapContentWidth(),
                        ) {
                            items(images) { image ->
                                ZoomableAsyncImage(
                                    model = image.url,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .height(64.dp)
                                        .wrapContentWidth(),
                                )
                            }
                        }
                    }
                    if (isDenied) {
                        val reason = (tool.approvalState as ToolApprovalState.Denied).reason
                        Text(
                            text = stringResource(R.string.chat_message_tool_denied) +
                                if (reason.isNotBlank()) ": $reason" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        } else {
            null
        },
    )

    if (isPending && tool.outcomeUnknown && onToolApproval == null) {
        Text(stringResource(R.string.agent_unknown), color = MaterialTheme.colorScheme.tertiary)
    }
    if (isPending && tool.outcomeUnknown && onToolApproval != null) {
        Column(Modifier.padding(8.dp)) {
            Text(stringResource(R.string.agent_unknown_result), color = MaterialTheme.colorScheme.error)
            FlowRow {
                TextButton(onClick = { onToolApproval(tool.approvalId, false,
                    "Previous attempt may have taken effect. Do not replay it; verify state before continuing.") }) {
                    Text(stringResource(R.string.agent_tool_skip))
                }
                FilledTonalButton(onClick = { onToolApproval(tool.approvalId, true, "") }) {
                    Text(stringResource(R.string.agent_tool_rerun))
                }
            }
        }
    }
    if (showDenyDialog && isPending && onToolApproval != null) {
        ToolDenyReasonDialog(
            callId = tool.approvalId,
            onDismiss = { showDenyDialog = false },
            onConfirm = { reason ->
                showDenyDialog = false
                onToolApproval(tool.approvalId, false, reason)
            }
        )
    }

    if (interaction.showResult) {
        ModalBottomSheet(
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
            ),
            onDismissRequest = { interaction.showResult = false },
            content = {
                if (task != null) {
                    SubagentDetail(task, partIndex, isPending)
                } else if (outputUnparsable) {
                    DefaultToolPreview(context = context)
                } else {
                    renderer.Preview(
                        context = context,
                        onDismissRequest = { interaction.showResult = false },
                    )
                }
            },
        )
    }
}

/**
 * 工具执行耗时；执行中随时间刷新，没有计时（拒绝、问答、旧消息）时为 null
 */
@Composable
private fun rememberToolDuration(tool: UIMessagePart.Tool, loading: Boolean): Duration? {
    val startedAt = tool.startedAt
    val finishedAt = tool.finishedAt
    val running = loading && startedAt != null && finishedAt == null
    val now by produceState(Clock.System.now(), running) {
        while (running) {
            value = Clock.System.now()
            delay(100)
        }
    }
    return when {
        startedAt == null -> null
        finishedAt != null -> finishedAt - startedAt
        running -> now - startedAt
        else -> null
    }
}

@Composable
private fun ApprovalActions(
    onReject: () -> Unit,
    onApprove: (() -> Unit)?,
    enabled: Boolean = true,
    approveLabel: Int = R.string.chat_message_tool_approve,
    modifier: Modifier = Modifier,
) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CompactIconButton(
            icon = HugeIcons.Cancel01,
            contentDescription = stringResource(R.string.chat_message_tool_deny),
            onClick = onReject,
            enabled = enabled,
            colors = IconButtonDefaults.filledTonalIconButtonColors(),
        )
        if (onApprove != null) {
            CompactIconButton(
                icon = HugeIcons.Tick01,
                contentDescription = stringResource(approveLabel),
                onClick = onApprove,
                enabled = enabled,
                colors = IconButtonDefaults.filledTonalIconButtonColors(),
            )
        }
    }
}

@Composable
private fun ChainOfThoughtScope.DebugSendRequestToolStep(
    tool: UIMessagePart.Tool,
    loading: Boolean,
    onApproval: ((DebugCardDecision) -> Unit)?,
    exposure: DebugCardExposure?,
    interaction: ChatUiInteractionState.Tool,
) {
    val metadata = tool.metadata
    fun meta(key: String) = (metadata?.get(key) as? JsonPrimitive)?.contentOrNull
    val cardId = meta("debug_request_id")
    val continuous = meta("debug_continuous") == "true"
    val pending = tool.isPending
    val deadline = if (pending && !cardId.isNullOrBlank() && onApproval != null) {
        val cards by koinInject<ChatDiagnostics>().cardDeadlines.collectAsStateWithLifecycle()
        cards[cardId]
    } else null
    val expired by produceState(initialValue = false, deadline) {
        if (deadline != null) {
            delay((deadline - System.currentTimeMillis()).coerceAtLeast(0L))
            value = true
        }
    }
    val ready = !cardId.isNullOrBlank() && !tool.outcomeUnknown &&
        (!pending || onApproval == null || (deadline != null && !expired))
    val arguments = tool.inputAsJson().jsonObjectOrNull
    val singleOnly = meta("debug_single_only") == "true" ||
        (arguments?.get("action") as? JsonPrimitive)?.contentOrNull?.equals("dump_request", ignoreCase = true) == true
    val target = meta("debug_target").orEmpty()
    val title = meta("debug_target_title")?.takeUnless { it.isBlank() || it == "unknown" }
        ?: stringResource(R.string.chat_page_new_chat)
    val model = meta("debug_model")?.takeUnless { it == "unknown" }
    val workspace = meta("debug_workspace")?.takeUnless { it == "none" }
    val reason = meta("debug_reason").orEmpty()
    val input = meta("debug_input") ?: (arguments?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()
    val answer = (tool.approvalState as? ToolApprovalState.Answered)?.answer
    val status = remember(answer) {
        answer?.let { runCatching { JsonInstant.parseToJsonElement(it).jsonObject["status"]?.jsonPrimitive?.content }.getOrNull() }
    }
    val label = when {
        pending && continuous && loading -> R.string.chat_debug_auto_sending
        pending && metadata != null && !ready -> R.string.chat_message_debug_unavailable
        pending -> R.string.chat_message_debug_send_title
        tool.approvalState is ToolApprovalState.Denied -> R.string.chat_message_debug_rejected
        status == "accepted" -> R.string.chat_message_debug_accepted
        status == "busy" -> R.string.chat_message_debug_busy
        status == "stale" -> R.string.chat_message_debug_stale
        status == "denied" -> R.string.chat_message_debug_rejected
        status != null -> R.string.chat_message_debug_unknown
        else -> R.string.chat_message_debug_send_title
    }
    val failed = !pending && label != R.string.chat_message_debug_accepted && !loading
    val interactive = pending && !continuous && metadata != null && ready && onApproval != null
    var openGrant by remember(tool.approvalId, cardId) { mutableStateOf(false) }
    var submitted by remember(tool.approvalId, cardId) { mutableStateOf(false) }
    val expanded = interaction.expanded ?: false
    fun decide(approved: Boolean, options: DebugGrantOptions? = null) {
        if (submitted || !pending || onApproval == null || (approved && !ready)) return
        submitted = true
        onApproval(DebugCardDecision(tool.approvalId, cardId, approved, options))
    }
    if (openGrant && interactive && !singleOnly && !submitted) {
        DebugGrantDialog(
            target = stringResource(R.string.chat_message_debug_send_target, title, target),
            detail = listOfNotNull(model, workspace).joinToString(" · "),
            confirmingAction = true,
            onDismiss = { openGrant = false },
            onConfirm = { options -> openGrant = false; decide(true, options) },
        )
    }
    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = { interaction.expanded = it },
        contentVisible = interactive || expanded,
        highlighted = interactive,
        icon = {
            if (loading && !pending) DotLoading(size = 10.dp) else Icon(
                if (failed) HugeIcons.AlertCircle else HugeIcons.Tools, null, Modifier.size(16.dp), tint = stepIconTint(failed = failed),
            )
        },
        label = {
            val summary = if (continuous) stringResource(R.string.chat_debug_auto_summary, target, stringResource(label))
                else stringResource(label)
            Text(summary, style = stepLabelTextStyle, color = stepLabelColor(failed),
                maxLines = stepLabelMaxLines, overflow = TextOverflow.Ellipsis)
        },
        extra = if (pending && onApproval != null && (interactive || !loading)) {
            {
                // A composed (or even measured) row is not evidence that the user saw this card.
                var visible by remember(cardId, exposure) { mutableStateOf(false) }
                if (interactive && exposure != null) {
                    LaunchedEffect(cardId, exposure, tool.approvalId) {
                        exposure.reportWhenVisible(tool.approvalId) { visible }
                    }
                }
                ApprovalActions(
                    modifier = Modifier.onGloballyPositioned { visible = !it.boundsInWindow().isEmpty },
                    onReject = { decide(false) },
                    onApprove = if (interactive) ({ decide(true) }) else null,
                    enabled = !submitted,
                    approveLabel = R.string.chat_message_debug_send_approve,
                )
            }
        } else null,
        content = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (ready) {
                    Text(stringResource(R.string.chat_message_debug_send_target, title, target), style = MaterialTheme.typography.titleSmallEmphasized)
                    val detail = listOfNotNull(model, workspace, cardId.takeUnless { pending }).joinToString(" · ")
                    if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (reason.isNotBlank()) Text(reason, style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.chat_message_debug_send_input), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
                StepContentBlock {
                    Text(input, style = MaterialTheme.typography.bodyMedium)
                }
                if (interactive) {
                    Text(stringResource(R.string.chat_message_debug_once_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!singleOnly) {
                        TextButton(enabled = !submitted, onClick = { openGrant = true }) {
                            Text(stringResource(R.string.chat_debug_shortcut))
                        }
                    }
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChainOfThoughtScope.AskUserToolStep(
    interaction: ChatUiInteractionState.Tool,
    tool: UIMessagePart.Tool,
    loading: Boolean,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)?,
) {
    val isPending = tool.isPending
    val isAnswered = tool.approvalState is ToolApprovalState.Answered
    val arguments = tool.inputAsJson()

    // Parse questions from arguments
    val questions = remember(arguments) {
        runCatching {
            arguments.jsonObject["questions"]?.jsonArray?.map { q ->
                val obj = q.jsonObject
                AskUserQuestion(
                    id = obj["id"]?.jsonPrimitive?.contentOrNull ?: "",
                    question = obj["question"]?.jsonPrimitive?.contentOrNull ?: "",
                    options = obj["options"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
                    selectionType = obj["selection_type"]?.jsonPrimitive?.contentOrNull ?: "text"
                )
            } ?: emptyList()
        }.getOrElse { emptyList() }
    }

    val answers = interaction.answers
    val multiAnswers = interaction.multiAnswers

    val firstQuestion = questions.firstOrNull()?.question ?: "..."

    // 仅等待回答时自动展开并高亮，已回答后收起为紧凑步骤行，按需点击展开回看
    val expanded = interaction.expanded ?: isPending

    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = { interaction.expanded = it },
        highlighted = isPending,
        icon = {
            if (loading) {
                DotLoading(size = 10.dp)
            } else {
                Icon(
                    imageVector = HugeIcons.BubbleChatQuestion,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = stepIconTint(),
                )
            }
        },
        label = {
            Text(
                text = if (questions.size <= 1) firstQuestion else stringResource(
                    R.string.chat_message_tool_ask_questions,
                    questions.size
                ),
                style = stepLabelTextStyle,
                color = stepLabelColor(),
                modifier = Modifier.shimmer(isLoading = loading),
                maxLines = stepLabelMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        },
        content = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                questions.forEach { q ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = q.question,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )

                        if (isPending && onToolAnswer != null) {
                            if (q.options.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    q.options.forEach { option ->
                                        val selectedOptions = multiAnswers[q.id] ?: emptySet()
                                        FilterChip(
                                            selected = if (q.selectionType == "multi") {
                                                option in selectedOptions
                                            } else {
                                                answers[q.id] == option
                                            },
                                            onClick = {
                                                if (q.selectionType == "multi") {
                                                    multiAnswers[q.id] = if (option in selectedOptions) {
                                                        selectedOptions - option
                                                    } else {
                                                        selectedOptions + option
                                                    }
                                                } else {
                                                    answers[q.id] = option
                                                }
                                            },
                                            label = {
                                                Text(
                                                    text = option,
                                                    style = MaterialTheme.typography.labelSmall,
                                                )
                                            },
                                        )
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = answers[q.id] ?: "",
                                onValueChange = { answers[q.id] = it },
                                modifier = Modifier.fillMaxWidth(),
                                textStyle = MaterialTheme.typography.bodySmall,
                                singleLine = false,
                                minLines = 1,
                                maxLines = 3,
                            )
                        } else if (isAnswered) {
                            // Show the user's answer
                            val answeredState = tool.approvalState as ToolApprovalState.Answered
                            val answerJson = runCatching {
                                JsonInstant.parseToJsonElement(answeredState.answer)
                            }.getOrNull()
                            val answerText = answerJson?.jsonObject?.get("answers")
                                ?.jsonObject?.get(q.id)?.jsonPrimitive?.contentOrNull
                                ?: answeredState.answer
                            Text(
                                text = answerText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                // Submit button
                if (isPending && onToolAnswer != null) {
                    FilledTonalButton(
                        onClick = {
                            val answerPayload = buildJsonObject {
                                put("answers", buildJsonObject {
                                    questions.forEach { q ->
                                        when (q.selectionType) {
                                            "multi" -> put(q.id, JsonPrimitive(
                                                (multiAnswers[q.id].orEmpty().toList() +
                                                    listOfNotNull(answers[q.id]?.takeIf { it.isNotBlank() }))
                                                    .joinToString(", ")
                                            ))
                                            else -> put(q.id, JsonPrimitive(answers[q.id] ?: ""))
                                        }
                                    }
                                })
                            }
                            onToolAnswer(tool.approvalId, answerPayload.toString())
                        },
                        enabled = questions.all { q ->
                            when (q.selectionType) {
                                "multi" -> !multiAnswers[q.id].isNullOrEmpty() || !answers[q.id].isNullOrBlank()
                                else -> !answers[q.id].isNullOrBlank()
                            }
                        },
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Tick01,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = stringResource(R.string.chat_message_tool_submit),
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
            }
        },
    )
}

private data class AskUserQuestion(
    val id: String,
    val question: String,
    val options: List<String>,
    val selectionType: String = "text", // "text" | "single" | "multi"
)

@Composable
private fun ToolDenyReasonDialog(
    callId: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var reason by remember(callId) { mutableStateOf("") }
    RikkaConfirmDialog(
        show = true,
        title = stringResource(R.string.chat_message_tool_deny_dialog_title),
        confirmText = stringResource(R.string.chat_message_tool_deny),
        dismissText = stringResource(android.R.string.cancel),
        onConfirm = { onConfirm(reason) },
        onDismiss = onDismiss,
    ) {
        OutlinedTextField(
            value = reason,
            onValueChange = { reason = it },
            label = { Text(stringResource(R.string.chat_message_tool_deny_dialog_hint)) },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            maxLines = 4,
        )
    }
}

@Composable
private fun TrimmedHistoryBadge(onClick: (() -> Unit)?) {
    Text(
        text = stringResource(R.string.chat_history_trimmed_badge),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .clip(MaterialTheme.shapes.extraSmall)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}
