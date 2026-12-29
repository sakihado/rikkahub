package me.rerere.rikkahub.ui.components.message

import android.content.ClipData
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Stop
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.subagent.ActivityEntry
import me.rerere.rikkahub.data.ai.subagent.ActivityKind
import me.rerere.rikkahub.data.ai.subagent.RunPhase
import me.rerere.rikkahub.data.ai.subagent.SourceLine
import me.rerere.rikkahub.data.ai.subagent.SourceSelection
import me.rerere.rikkahub.data.ai.subagent.SubagentTask
import me.rerere.rikkahub.data.ai.subagent.TaskStatus
import me.rerere.rikkahub.data.ai.subagent.directory
import me.rerere.rikkahub.data.ai.subagent.subagentTask
import me.rerere.rikkahub.utils.openUrl
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit
import kotlin.uuid.Uuid

/** Bound by the interactive timeline only. Exports and other read-only hosts have no actions. */
internal class SubagentControls(
    val observe: (Uuid, Int) -> Flow<SubagentTask?>,
    val stop: (Uuid, Uuid) -> Boolean,
    val preview: suspend (SourceSelection) -> List<SourceLine>?,
)

internal val LocalSubagentControls = staticCompositionLocalOf<SubagentControls?> { null }

@Composable
internal fun rememberSubagentTask(parent: UIMessage, index: Int, call: UIMessagePart.Tool, detail: Boolean): SubagentTask? {
    if (call.delegation == null || !call.isLocallyOwned || call.toolName != "delegate_task") return null
    val receipt = remember(parent.id, parent.stopReason, parent.committedPartCount, index, call) {
        parent.subagentTask(index)
    } ?: return null
    val controls = LocalSubagentControls.current ?: return receipt
    val run = receipt.runId
    // Completed rows need no live subscription until the user opens their trace; v2 display calls
    // stay retired while open/running and resolve live ownership via controls.observe.
    if (!detail && (call.isExecuted || call.isInterrupted || (call.isPending && !call.retired))) return receipt
    if (run == null && !call.retired) return receipt
    return key(controls, parent.id, index, run) {
        val updates = remember { controls.observe(receipt.parentId, index) }
        val live by updates.collectAsStateWithLifecycle(initialValue = null)
        val matched = live?.takeIf { it.runId == run && it.parentId == receipt.parentId }
        val activity = matched?.activity
        val ownership = when (matched?.status) {
            TaskStatus.RUNNING, TaskStatus.STOPPING, TaskStatus.SETTLING ->
                me.rerere.rikkahub.data.ai.subagent.SubagentOwnership.RUNNING
            TaskStatus.WAITING_APPROVAL, TaskStatus.QUEUED ->
                me.rerere.rikkahub.data.ai.subagent.SubagentOwnership.OPEN
            else -> me.rerere.rikkahub.data.ai.subagent.SubagentOwnership.NONE
        }
        // Never let a stale emission overwrite a newer committed receipt or revive a stop button.
        remember(receipt, activity, ownership) {
            if (activity == null && ownership == me.rerere.rikkahub.data.ai.subagent.SubagentOwnership.NONE) receipt
            else parent.subagentTask(index, activity, ownership)
        }
    }
}

internal val SubagentTask.hasProblem: Boolean
    get() = when (status) {
        TaskStatus.FAILED, TaskStatus.UNKNOWN, TaskStatus.INTERRUPTED, TaskStatus.BLOCKED, TaskStatus.TIMEOUT,
        TaskStatus.LIMITED, TaskStatus.TRUNCATED, TaskStatus.UNAVAILABLE, TaskStatus.DENIED -> true
        else -> false
    }

private fun TaskStatus.label() = when (this) {
    TaskStatus.WAITING_APPROVAL -> R.string.chat_subagent_pending
    TaskStatus.QUEUED -> R.string.chat_subagent_queued
    TaskStatus.RUNNING -> R.string.chat_subagent_running
    TaskStatus.STOPPING -> R.string.chat_subagent_stopping
    TaskStatus.SETTLING -> R.string.chat_subagent_settling
    TaskStatus.DENIED -> R.string.chat_subagent_denied
    TaskStatus.INTERRUPTED -> R.string.chat_subagent_interrupted
    TaskStatus.UNKNOWN -> R.string.chat_subagent_unknown
    TaskStatus.COMPLETED -> R.string.chat_subagent_completed
    TaskStatus.FAILED -> R.string.chat_subagent_failed
    TaskStatus.CANCELLED -> R.string.chat_subagent_cancelled
    TaskStatus.BLOCKED -> R.string.chat_subagent_blocked
    TaskStatus.TIMEOUT -> R.string.chat_subagent_timeout
    TaskStatus.LIMITED -> R.string.chat_subagent_limited
    TaskStatus.TRUNCATED -> R.string.chat_subagent_truncated
    TaskStatus.UNAVAILABLE -> R.string.chat_subagent_unavailable
}

@Composable
internal fun SubagentTask.title(): String {
    val role = when (request?.profile) {
        "explore" -> R.string.chat_subagent_explore
        "review" -> R.string.chat_subagent_review
        "research" -> R.string.chat_subagent_research
        else -> R.string.chat_subagent_name
    }
    return stringResource(role) + " · " + stringResource(status.label())
}

@Composable
internal fun StopSubagentButton(task: SubagentTask) {
    val controls = LocalSubagentControls.current ?: return
    val run = task.runId ?: return
    if (!task.canStop) return
    IconButton(onClick = { controls.stop(task.parentId, run) }) {
        Icon(HugeIcons.Stop, stringResource(R.string.chat_subagent_stop), tint = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun TaskStats(task: SubagentTask, detail: Boolean) {
    val activity = task.activity
    val result = task.result
    val model = task.modelLabel ?: result?.model ?: activity?.model
    val usage = result?.usage ?: activity?.usage
    val steps = result?.steps ?: activity?.steps
    val calls = result?.toolCalls ?: activity?.toolCalls
    val style = MaterialTheme.typography.labelSmall
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    if (model != null) Text(stringResource(R.string.chat_subagent_model, model), style = style, color = color)
    if (steps != null && calls != null) {
        var counts = stringResource(R.string.chat_subagent_steps, steps, calls)
        if (usage != null) counts += " · " + stringResource(R.string.chat_subagent_tokens, usage.totalTokens)
        val elapsed = result?.elapsedMs ?: activity?.durationMs
        if (elapsed != null) counts += " · " + elapsed.milliseconds.toString(DurationUnit.SECONDS, 1)
        Text(counts, style = style, color = color)
    }
    if (detail && usage != null) {
        Text(stringResource(R.string.chat_subagent_usage, usage.promptTokens, usage.completionTokens, usage.cachedTokens),
            style = style, color = color)
    }
}

@Composable
internal fun SubagentSummary(task: SubagentTask, pending: Boolean, detail: Boolean = false) {
    val request = task.request
    val result = task.result
    val activity = task.activity
    val fullText = pending || detail
    val objective = request?.task ?: stringResource(R.string.chat_subagent_unavailable)
    Text(objective, style = MaterialTheme.typography.bodyMedium,
        maxLines = if (fullText) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
    if (fullText && request != null) {
        val path = directory(request)
        val grant = when {
            path != null -> stringResource(R.string.chat_subagent_files, path)
            request.profile == "research" -> stringResource(R.string.chat_subagent_web)
            else -> stringResource(R.string.chat_subagent_text)
        }
        Text(grant, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        if (pending) Text(stringResource(R.string.chat_subagent_cost), style = MaterialTheme.typography.bodySmall)
    }
    if (task.status == TaskStatus.RUNNING && activity != null) {
        val progress = when (activity.phase) {
            RunPhase.TOOLS -> activity.runningTools.values.joinToString(" · ")
            RunPhase.MODEL -> stringResource(R.string.chat_subagent_model_start, activity.steps)
            else -> null
        }
        if (progress != null) Text(progress, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    }
    TaskStats(task, detail)
    val summary = result?.summary.orEmpty()
    if (summary.isNotBlank()) {
        if (detail) SectionLabel(R.string.chat_subagent_result)
        Text(summary, style = MaterialTheme.typography.bodySmall,
            maxLines = if (detail) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis)
    }
    result?.reason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

@Composable
private fun SectionLabel(label: Int) {
    Text(stringResource(label), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmallEmphasized)
}

@Composable
internal fun SubagentDetail(task: SubagentTask, index: Int, pending: Boolean) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(task.title(), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            StopSubagentButton(task)
        }
        SectionLabel(R.string.chat_subagent_objective)
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { SubagentSummary(task, pending, detail = true) }
        }
        val sources = task.result?.sources.orEmpty()
        if (sources.isNotEmpty() && task.runId != null) {
            SectionLabel(R.string.chat_subagent_sources)
            sources.forEachIndexed { sourceIndex, source ->
                val selection = SourceSelection(task.parentId, index, task.runId, sourceIndex)
                key(selection, source) {
                    val location = source.location + (source.line?.let { ":$it" } ?: "")
                    if (task.result?.profile == "research") {
                        val context = LocalContext.current
                        Text(location, Modifier.fillMaxWidth().clickable { context.openUrl(source.location) }.padding(vertical = 10.dp),
                            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
                    } else {
                        FileSource(location, selection, task.workspaceRef != null)
                    }
                }
            }
        }
        if (task.runId != null) {
            SectionLabel(R.string.chat_subagent_activity)
            val trace = task.activity?.trace.orEmpty()
            if (trace.isEmpty()) Text(stringResource(R.string.chat_subagent_no_trace), style = MaterialTheme.typography.bodySmall)
            trace.asReversed().forEach { TraceRow(it) }
        }
    }
}

@Composable
private fun TraceRow(entry: ActivityEntry) {
    val label = when (entry.kind) {
        ActivityKind.MODEL_STARTED -> stringResource(R.string.chat_subagent_model_start, entry.step)
        ActivityKind.MODEL_RETURNED -> stringResource(R.string.chat_subagent_model_return, entry.step)
        ActivityKind.TOOL_STARTED -> stringResource(R.string.chat_subagent_tool_start, entry.toolName.orEmpty())
        ActivityKind.TOOL_RETURNED -> stringResource(R.string.chat_subagent_tool_return, entry.toolName.orEmpty())
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(entry.elapsedMs.milliseconds.toString(DurationUnit.SECONDS, 1), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun FileSource(location: String, selection: SourceSelection, hasIdentity: Boolean) {
    val controls = LocalSubagentControls.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<List<SourceLine>?>(null) }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(location, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                IconButton(onClick = {
                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Source", location))) }
                }) { Icon(HugeIcons.Copy01, stringResource(R.string.copy)) }
            }
            if (!hasIdentity || controls == null) {
                Text(stringResource(R.string.chat_subagent_no_location), style = MaterialTheme.typography.bodySmall)
            } else {
                // No LaunchedEffect: a restored sheet or a scroll must never initiate a workspace read.
                TextButton(enabled = !loading, onClick = {
                    loading = true
                    scope.launch {
                        try {
                            preview = controls.preview(selection).orEmpty()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            preview = emptyList()
                        } finally {
                            loading = false
                        }
                    }
                }) { Text(stringResource(R.string.chat_subagent_preview)) }
            }
            preview?.let { lines ->
                Text(stringResource(if (lines.isEmpty()) R.string.chat_subagent_preview_unavailable else R.string.chat_subagent_preview_title),
                    style = MaterialTheme.typography.labelSmall)
                lines.forEach { line ->
                    Text("${line.number}  ${line.text}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                        color = if (line.cited) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
