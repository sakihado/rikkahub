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
    var intent by remember { mutableStateOf(MaintenanceIntent.SMART) }
    var scope by remember { mutableStateOf(MaintenanceScope.AUTO) }
    var goal by remember { mutableStateOf(MaintenanceGoal.AUTO) }
    var amount by remember(goal) { mutableStateOf("") }
    var number by remember(scope) { mutableStateOf("") }
    var through by remember(scope, number) { mutableStateOf("") }
    var turns by remember { mutableStateOf("") }
    var steps by remember { mutableStateOf("") }
    var protect by remember { mutableStateOf("") }
    var active by remember { mutableStateOf(true) }
    var attachments by remember { mutableStateOf(false) }
    val allowIndex = intent == MaintenanceIntent.TRIM_ONLY && goal == MaintenanceGoal.MAX && active && !attachments
    var compact by remember(allowIndex) { mutableStateOf(false) }
    var focus by remember { mutableStateOf("") }
    var rows by remember { mutableStateOf<List<MaintenanceRow>>(emptyList()) }
    val anchor = rows.firstOrNull { it.number == number.toIntOrNull() }
    val options = runCatching {
        fun String.optional() = takeIf { it.isNotBlank() }?.toInt()
        val ids = protect.split(',', '，', ' ').filter { it.isNotBlank() }.map { n -> rows.first { it.number == n.toInt() }.messageId }
        MaintenanceOptions(intent, scope, anchor?.messageId, through.optional(), turns.optional(), steps.optional(),
            active, attachments, ids, goal, amount.optional(), if (intent == MaintenanceIntent.TRIM_ONLY) "" else focus,
            compactReads = compact)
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
    val confirm = paid && intent == MaintenanceIntent.SMART
    var accepted by remember(current?.version) { mutableStateOf(false) }
    RikkaConfirmDialog(
        show = true,
        title = stringResource(R.string.maintenance_title),
        confirmText = stringResource(if (paid) R.string.maintenance_apply_paid else R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        confirmEnabled = !busy && current?.canApply == true && (!confirm || accepted),
        onConfirm = {
            if (current != null && options != null) onApply(ConversationAction.Maintain(options, current.version, confirm && accepted))
        },
        onDismiss = onDismiss,
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Choice(R.string.maintenance_intent, R.array.maintenance_intent_choices, intent.ordinal) { intent = MaintenanceIntent.entries[it] }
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
            Choice(R.string.maintenance_goal, R.array.maintenance_goal_choices, goal.ordinal) { goal = MaintenanceGoal.entries[it] }
            if (goal == MaintenanceGoal.RELEASE || goal == MaintenanceGoal.SIZE) {
                NumberField(R.string.maintenance_tokens, amount) { amount = it }
            }
            Text(stringResource(R.string.maintenance_default))
            NumberField(R.string.maintenance_keep_turns, turns) { turns = it }
            NumberField(R.string.maintenance_keep_steps, steps) { steps = it }
            Toggle(R.string.maintenance_protect_active, active) { active = it }
            Toggle(R.string.maintenance_include_attachments, attachments) { attachments = it }
            if (allowIndex) Toggle(R.string.maintenance_index_reads, compact) { compact = it }
            OutlinedTextField(protect, { protect = it }, label = { Text(stringResource(R.string.maintenance_protect)) })
            if (intent != MaintenanceIntent.TRIM_ONLY) {
                OutlinedTextField(focus, { if (it.length <= 4096) focus = it }, label = { Text(stringResource(R.string.maintenance_focus)) })
            }
            when {
                busy -> Text(stringResource(R.string.maintenance_busy))
                error != null -> Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                options == null -> Text(stringResource(R.string.maintenance_invalid))
                current == null -> Text(stringResource(R.string.maintenance_loading))
                else -> {
                    PlanDetails(current)
                    if (confirm) Toggle(R.string.maintenance_accept, accepted) { accepted = it }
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
    Text(stringResource(maintenanceReason(plan.reason)), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.maintenance_summary, plan.estimatedNetTokens, plan.before, plan.counts["TRIM"] ?: 0,
        plan.attachments, plan.counts["HANDOFF"] ?: 0))
    if (plan.indexedCalls > 0) Text(stringResource(R.string.maintenance_indexed, plan.indexedCalls))
    if (plan.reused > 0) Text(stringResource(R.string.maintenance_reused, plan.reused))
    val changed = plan.rows.filter { it.trim > 0 || it.handoff > 0 }
    if (changed.isNotEmpty()) Text(changed.joinToString { "#${it.number}" })
    val reasons = mutableListOf<String>()
    for ((key, count) in plan.counts) {
        val label = when (key) {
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
            else -> continue
        }
        reasons.add("${stringResource(label)} $count")
    }
    if (reasons.isNotEmpty()) Text(stringResource(R.string.maintenance_retained) + reasons.joinToString(" · "))
    if ((plan.shortfall ?: 0) > 0) Text("${stringResource(R.string.maintenance_shortfall)} ${plan.shortfall} tokens")
    Text(if (plan.requiresModel) stringResource(R.string.maintenance_charged, plan.summaryInput ?: 0)
        else stringResource(R.string.maintenance_local))
}

internal fun maintenanceReason(key: String) = when (key) {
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
