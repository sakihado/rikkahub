package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.uuid.Uuid
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.context.MaintenanceGoal
import me.rerere.rikkahub.data.ai.context.MaintenanceIntent
import me.rerere.rikkahub.data.ai.context.MaintenanceOptions
import me.rerere.rikkahub.data.ai.context.MaintenancePreview
import me.rerere.rikkahub.data.ai.context.MaintenanceRow
import me.rerere.rikkahub.data.ai.context.MaintenanceScope
import me.rerere.rikkahub.service.ConversationAction
import me.rerere.ui.components.RikkaConfirmDialog

@Composable
internal fun MaintenanceDialog(
    busy: Boolean,
    preview: suspend (MaintenanceOptions) -> MaintenancePreview,
    onDismiss: () -> Unit,
    onApply: (ConversationAction.Maintain) -> Unit,
) {
    val tasks = listOf(MaintenanceIntent.CLEAN_TOOLS, MaintenanceIntent.FINISHED, MaintenanceIntent.TARGET)
    var intent by remember { mutableStateOf(tasks.first()) }
    var scope by remember { mutableStateOf(MaintenanceScope.AUTO) }
    var goal by remember(intent) {
        mutableStateOf(if (intent == MaintenanceIntent.TARGET) MaintenanceGoal.SIZE else MaintenanceGoal.AUTO)
    }
    var amount by remember(goal) { mutableStateOf("") }
    var number by remember(scope) { mutableStateOf("") }
    var through by remember(scope, number) { mutableStateOf("") }
    var turns by remember { mutableStateOf("") }
    var steps by remember { mutableStateOf("") }
    var protect by remember { mutableStateOf(emptyList<Uuid>()) }
    var move by remember(intent) { mutableStateOf(false) }
    var activated by remember(move) { mutableStateOf(false) }
    var toolsOnly by remember(intent) { mutableStateOf(false) }
    val local = intent == MaintenanceIntent.CLEAN_TOOLS || toolsOnly
    var recent by remember(intent, local) { mutableStateOf(false) }
    var attachments by remember(intent, local) { mutableStateOf(false) }
    var focus by remember(intent, local) { mutableStateOf("") }
    var details by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    var rows by remember { mutableStateOf<List<MaintenanceRow>>(emptyList()) }
    val anchor = rows.firstOrNull { it.number == number.toIntOrNull() }
    val options = runCatching {
        fun String.optional() = takeIf { it.isNotBlank() }?.toInt()
        MaintenanceOptions(intent, scope, anchor?.messageId, through.optional(), turns.optional(), steps.optional(),
            includeAttachments = attachments, protect = protect, goal = goal, tokens = amount.optional(), focus = focus,
            moveCompleted = move, includeActivated = activated, includeRecent = recent, toolsOnly = toolsOnly)
    }.getOrNull()
    var plan by remember(options, busy) { mutableStateOf<MaintenancePreview?>(null) }
    var error by remember(options, busy) { mutableStateOf<String?>(null) }
    LaunchedEffect(options, busy, steps) {
        if (busy) return@LaunchedEffect
        try {
            if (options == null) {
                val count = steps.toIntOrNull()?.takeIf { it in 1..1000 }
                if (rows.isEmpty() || scope == MaintenanceScope.BATCHES) {
                    rows = preview(MaintenanceOptions(intent = MaintenanceIntent.TRIM_ONLY, keepSteps = count)).rows
                }
                return@LaunchedEffect
            }
            delay(240)
            val result = preview(options)
            rows = result.rows
            plan = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message.orEmpty()
        }
    }
    val current = plan
    val paid = current?.requiresModel == true
    var accepted by remember(current?.version) { mutableStateOf(false) }
    RikkaConfirmDialog(
        show = true,
        title = stringResource(R.string.maintenance_title),
        confirmText = stringResource(if (paid) R.string.maintenance_apply_paid else R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        confirmEnabled = !busy && current?.canApply == true && (!paid || accepted),
        onConfirm = {
            if (current != null && options != null) onApply(ConversationAction.Maintain(options, current.version, paid && accepted))
        },
        onDismiss = onDismiss,
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Choice(R.string.maintenance_intent, R.array.maintenance_tasks, tasks.indexOf(intent)) { intent = tasks[it] }
            if (intent == MaintenanceIntent.CLEAN_TOOLS) {
                Text(stringResource(R.string.maintenance_preserve_text))
                Toggle(R.string.maintenance_move_completed, move) { move = it }
                if (move) Toggle(R.string.maintenance_include_activated, activated) { activated = it }
            }
            if (intent == MaintenanceIntent.TARGET) {
                val goals = listOf(MaintenanceGoal.SIZE, MaintenanceGoal.RELEASE)
                Choice(R.string.maintenance_goal, R.array.maintenance_targets, goals.indexOf(goal)) { goal = goals[it] }
                NumberField(R.string.maintenance_tokens, amount) { amount = it }
                Toggle(R.string.maintenance_tools_only, toolsOnly) { toolsOnly = it }
            }
            if (!local) {
                Toggle(R.string.maintenance_include_recent, recent) { recent = it }
                Toggle(R.string.maintenance_include_attachments, attachments) { attachments = it }
                OutlinedTextField(focus, { if (it.length <= 4096) focus = it }, label = { Text(stringResource(R.string.maintenance_focus)) })
            }
            TextButton(onClick = { advanced = !advanced }) {
                Text(stringResource(R.string.maintenance_scope) + " · " +
                    stringArrayResource(R.array.maintenance_scope_choices)[scope.ordinal] + if (advanced) " ▴" else " ▾")
            }
            if (advanced) {
                Choice(R.string.maintenance_scope, R.array.maintenance_scope_choices, scope.ordinal) { scope = MaintenanceScope.entries[it] }
                if (scope != MaintenanceScope.AUTO && scope != MaintenanceScope.ALL) {
                    val valid = rows.filter { when (scope) {
                        MaintenanceScope.PHASE -> it.phase
                        MaintenanceScope.BATCHES -> it.cuts.isNotEmpty()
                        else -> true
                    } }
                    Text(if (valid.isEmpty()) stringResource(R.string.maintenance_no_boundary)
                        else stringResource(R.string.maintenance_range, valid.joinToString { it.number.toString() }))
                    NumberField(R.string.maintenance_choose_message, number) { number = it }
                    if (scope == MaintenanceScope.BATCHES && anchor != null) {
                        Text(stringResource(R.string.maintenance_step, anchor.cuts.joinToString()))
                        NumberField(R.string.maintenance_through_parts, through) { through = it }
                    }
                }
                Text(stringResource(R.string.maintenance_default))
                NumberField(R.string.maintenance_keep_turns, turns) { turns = it }
                NumberField(R.string.maintenance_keep_steps, steps) { steps = it }
            }
            TextButton(onClick = { details = !details }) {
                Text(stringResource(R.string.maintenance_details) + " (${protect.size})" + if (details) " ▴" else " ▾")
            }
            if (details) {
                Text(stringResource(R.string.maintenance_tool_rows))
                var page by remember(rows.size) { mutableStateOf(0) }
                for (row in rows.drop(page).take(20)) {
                    val kept = mutableListOf<String>()
                    for ((key, count) in row.retainedTools) {
                        kept.add(stringResource(keptLabel(key) ?: continue) + " $count")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(row.messageId in protect, { checked ->
                            protect = if (checked) protect + row.messageId else protect - row.messageId
                        }, enabled = row.messageId in protect || protect.size < 100)
                        Text("#${row.number} · ${row.references} / ${row.folded} / ${row.indexed} " + kept.joinToString())
                    }
                }
                Row {
                    TextButton(enabled = page > 0, onClick = { page -= 20 }) { Text("←") }
                    TextButton(enabled = page + 20 < rows.size, onClick = { page += 20 }) { Text("→") }
                    if (protect.isNotEmpty()) TextButton(onClick = { protect = emptyList() }) {
                        Text(stringResource(R.string.maintenance_clear_exceptions))
                    }
                }
            }
            when {
                busy -> Text(stringResource(R.string.maintenance_busy))
                error != null -> Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                options == null -> Text(stringResource(R.string.maintenance_invalid))
                current == null -> Text(stringResource(R.string.maintenance_loading))
                else -> {
                    PlanDetails(current)
                    if (paid) Toggle(R.string.maintenance_accept, accepted) { accepted = it }
                }
            }
        }
    }
}

@Composable
private fun Choice(label: Int, choices: Int, selected: Int, change: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val values = stringArrayResource(choices)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label))
        TextButton(onClick = { expanded = true }) { Text(values[selected] + " ▾") }
        DropdownMenu(expanded, { expanded = false }) {
            values.forEachIndexed { index, value ->
                DropdownMenuItem(text = { Text(value) }, onClick = { change(index); expanded = false })
            }
        }
    }
}

@Composable
private fun NumberField(label: Int, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), label = { Text(stringResource(label)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
}

@Composable
private fun Toggle(label: Int, value: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(value, change)
        Text(stringResource(label))
    }
}

@Composable
private fun PlanDetails(plan: MaintenancePreview) {
    Text(stringResource(R.string.maintenance_history_only) + " · ${plan.before} → ${plan.before - plan.estimatedNetTokens} tokens" +
        (plan.target?.let { " · ${stringResource(R.string.maintenance_goal)} $it" } ?: ""))
    plan.lastDeferred?.let { Text(stringResource(R.string.maintenance_last_deferred, stringResource(maintenanceReason(it)))) }
    plan.feedback?.let {
        Text(stringResource(R.string.maintenance_feedback, it.preference, it.percent, it.trusted, it.samples,
            if (it.trusted > 0) it.hits.toString() else "—"))
    }
    plan.tools?.let {
        Text(stringResource(R.string.maintenance_composition, it.working, it.activated, it.activatedTokens, it.mandatory, it.other))
        Text(stringResource(R.string.maintenance_available, it.releasable, it.fallback))
        Text(stringResource(R.string.maintenance_residual, it.arguments, it.results, it.references))
        Text(stringResource(if (plan.readBack) R.string.maintenance_read_back else R.string.maintenance_manual_restore))
    }
    Text(stringResource(maintenanceReason(plan.reason)), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.maintenance_summary, plan.estimatedNetTokens, plan.before, plan.counts["TRIM"] ?: 0,
        plan.attachments, plan.counts["HANDOFF"] ?: 0))
    if (plan.indexedCalls > 0) Text(stringResource(R.string.maintenance_indexed, plan.indexedCalls))
    if (plan.reused > 0) Text(stringResource(R.string.maintenance_reused, plan.reused))
    val changed = plan.rows.filter { it.trim > 0 || it.handoff > 0 }
    if (changed.isNotEmpty()) Text(changed.joinToString(limit = 30) { "#${it.number}" })
    val reasons = mutableListOf<String>()
    for ((key, count) in plan.counts) {
        val label = keptLabel(key) ?: continue
        reasons.add("${stringResource(label)} $count")
    }
    if (reasons.isNotEmpty()) Text(stringResource(R.string.maintenance_retained) + reasons.joinToString(" · "))
    if ((plan.shortfall ?: 0) > 0) Text("${stringResource(R.string.maintenance_shortfall)} ${plan.shortfall} tokens")
    plan.limitation?.let { Text(stringResource(maintenanceReason(it))) }
    Text(if (plan.requiresModel) stringResource(R.string.maintenance_charged, plan.summaryInput ?: 0)
        else stringResource(R.string.maintenance_local))
}

private fun keptLabel(key: String): Int? = when (key) {
    "KEEP" -> R.string.maintenance_kept_keep
    "PIN" -> R.string.maintenance_kept_pin
    "ONCE" -> R.string.maintenance_kept_once
    "DECISION" -> R.string.maintenance_kept_decision
    "INCOMPLETE" -> R.string.maintenance_kept_incomplete
    "PROTOCOL" -> R.string.maintenance_kept_protocol
    "ACTIVE" -> R.string.maintenance_kept_active
    "COVERED" -> R.string.maintenance_kept_covered
    "RECENT_BATCH" -> R.string.maintenance_kept_recent_batch
    "RECENT_TURN" -> R.string.maintenance_kept_recent_turn
    "CURRENT" -> R.string.maintenance_kept_current
    "OUTSIDE_RANGE" -> R.string.maintenance_kept_outside_range
    "NOT_SELECTED" -> R.string.maintenance_kept_not_selected
    "NO_GAIN" -> R.string.maintenance_kept_no_gain
    "FALLBACK" -> R.string.maintenance_kept_fallback
    "ALREADY_REDUCED" -> R.string.maintenance_kept_already_reduced
    "BODY_KEPT" -> R.string.maintenance_kept_body_kept
    else -> null
}

internal fun maintenanceReason(key: String) = when (key) {
    "wait_batch" -> R.string.maintenance_why_wait_batch
    "rewrite_cost" -> R.string.maintenance_why_rewrite_cost
    "protected_floor" -> R.string.maintenance_why_protected_floor
    "unverified_input" -> R.string.maintenance_why_unverified_input
    "tools_only" -> R.string.maintenance_why_tools_only
    "single_handoff" -> R.string.maintenance_why_single_handoff
    "not_worthwhile" -> R.string.maintenance_why_not_worthwhile
    "sufficient" -> R.string.maintenance_why_sufficient
    "no_safe_range" -> R.string.maintenance_why_no_safe_range
    "handoff_budget" -> R.string.maintenance_why_handoff_budget
    "handoff_failed" -> R.string.maintenance_why_handoff_failed
    "same_source" -> R.string.maintenance_why_same_source
    "manual" -> R.string.maintenance_why_manual
    "goal" -> R.string.maintenance_why_goal
    "closed_phase" -> R.string.maintenance_why_closed_phase
    "redundancy" -> R.string.maintenance_why_redundancy
    "preference" -> R.string.maintenance_why_preference
    "window" -> R.string.maintenance_why_window
    "headroom" -> R.string.maintenance_why_headroom
    else -> R.string.maintenance_title
}
