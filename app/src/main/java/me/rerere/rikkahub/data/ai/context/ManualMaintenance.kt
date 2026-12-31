package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.ContextSource
import me.rerere.rikkahub.data.model.OmittedBlock
import me.rerere.rikkahub.data.model.withOmission
import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.AttachmentSize
import me.rerere.rikkahub.data.model.omitAttachments
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

@Serializable
enum class MaintenanceScope { AUTO, ALL, BEFORE, MESSAGE, PHASE, BATCHES }

@Serializable
enum class MaintenanceGoal { AUTO, RELEASE, SIZE, MAX }

/** IDs always refer to the selected, non-excluded branch. No provider, prompt template or stored plan on the wire. */
@Serializable
data class MaintenanceOptions(
    val intent: MaintenanceIntent = MaintenanceIntent.SMART,
    val scope: MaintenanceScope = MaintenanceScope.AUTO,
    val messageId: Uuid? = null,
    val throughParts: Int? = null,
    val keepTurns: Int? = null,
    val keepSteps: Int? = null,
    val protectActive: Boolean = true,
    val includeAttachments: Boolean = false,
    val protect: List<Uuid> = emptyList(),
    val goal: MaintenanceGoal = MaintenanceGoal.AUTO,
    val tokens: Int? = null,
    val focus: String = "",
    // Opt-in representation only. Never infer a wider scope from old TRIM_ONLY/MAX options.
    val compactReads: Boolean = false,
    // Independent, one-confirmation grants. Never derive them from a legacy goal or protection switch.
    val moveCompleted: Boolean = false,
    val includeActivated: Boolean = false,
    val includeRecent: Boolean = false,
    val toolsOnly: Boolean = false,
) {
    internal val onlyTools get() = intent == MaintenanceIntent.CLEAN_TOOLS || toolsOnly
    internal val sizeGoal get() = goal == MaintenanceGoal.SIZE || goal == MaintenanceGoal.RELEASE
    internal val indexReads get() = compactReads || moveCompleted

    init {
        require(!toolsOnly || intent == MaintenanceIntent.TARGET)
        require(!moveCompleted || intent == MaintenanceIntent.CLEAN_TOOLS)
        require(!includeActivated || moveCompleted)
        require(!includeRecent || intent.directed && !onlyTools)
        require(!onlyTools || !includeAttachments && focus.isBlank())
        if (intent.directed) {
            require(protectActive)
            require((intent == MaintenanceIntent.TARGET) == (goal == MaintenanceGoal.SIZE || goal == MaintenanceGoal.RELEASE))
        }
        require(!compactReads || intent == MaintenanceIntent.TRIM_ONLY && goal == MaintenanceGoal.MAX &&
            protectActive && !includeAttachments)
        require((scope in setOf(MaintenanceScope.AUTO, MaintenanceScope.ALL)) == (messageId == null))
        require((scope == MaintenanceScope.BATCHES) == (throughParts != null) && (throughParts ?: 1) > 0)
        require((goal == MaintenanceGoal.RELEASE || goal == MaintenanceGoal.SIZE) == (tokens != null) && (tokens ?: 1) > 0)
        require((keepTurns ?: 0) in 0..1000 && (keepSteps ?: 1) in 1..1000)
        require(protect.size <= 100 && focus.length <= 4096)
    }

    internal fun target(before: Int): Int? = when (goal) {
        MaintenanceGoal.AUTO -> if (intent.directed) 0 else null
        MaintenanceGoal.RELEASE -> before - checkNotNull(tokens)
        MaintenanceGoal.SIZE -> tokens
        MaintenanceGoal.MAX -> 0
    }
}

/** Resolve once, before either pass. An invalid boundary is never interpreted as "all". */
internal class ManualSelection(history: ContextHistory, val options: MaintenanceOptions, keepSteps: Int) {
    private val messages = history.modelBranch
    private val positions = history.modelPositions
    private val card = history.cards[options.messageId]
    private val selected = card?.ids?.filter { it in positions }.orEmpty()
    private val boundary = if (options.scope == MaintenanceScope.BATCHES && card != null) {
        card.rows.singleOrNull { it.end == options.throughParts && it.original.parts.isNotEmpty() }
            ?: throw IllegalArgumentException("批次边界已变化")
    } else null
    private val anchorId = boundary?.original?.id ?: selected.firstOrNull() ?: options.messageId
    private val anchor = positions[anchorId] ?: -1
    val beforeIndex = anchor.takeIf { options.scope == MaintenanceScope.BEFORE }
    private val validPhase = options.scope == MaintenanceScope.PHASE && options.messageId in history.work.addressablePhases
    private val current = messages.questionStart
    private val phaseStart = if (validPhase && anchor >= 0) {
        messages.take(anchor).indexOfLast { it.id in history.work.boundaries } + 1
    } else 0
    private val cut = when {
        options.scope == MaintenanceScope.BATCHES -> boundary?.original?.parts?.size ?: options.throughParts
        validPhase && anchor >= current -> {
            val through = history.work.phaseEnds.singleOrNull { it.branch.last() == options.messageId }?.throughParts
            through?.let { messages[anchor].phaseCut(it) }
        }
        else -> null
    }
    private val validCut = cut != null && ContextPlanner.completedPrefixes(history, anchorId, keepSteps)
        .any { it.throughParts == cut }

    init {
        require(card == null || options.scope != MaintenanceScope.PHASE) { "请指定实际阶段结束原件" }
        require((options.messageId == null || anchor >= 0) && options.protect.all { id ->
            id in positions || history.cards[id]?.ids?.any { it in positions } == true
        }) { "维护范围已失效" }
    }

    val range = when (options.scope) {
        MaintenanceScope.MESSAGE -> HandoffRange.Messages(messages[anchor].id, selected.lastOrNull() ?: messages[anchor].id)
        MaintenanceScope.PHASE -> HandoffRange.Phase(messages[anchor].id)
        MaintenanceScope.BATCHES -> HandoffRange.Batches(messages[anchor].id, checkNotNull(cut))
        else -> null
    }

    private fun beforeCut(index: Int, unit: ContextUnit): Boolean {
        if (!validCut) return false
        if (index == anchor) return unit.index < checkNotNull(cut)
        return index < anchor && messages[anchor].originalSite != null &&
            messages[anchor].answerOrInput == messages[index].answerOrInput
    }

    fun includes(unit: ContextUnit): Boolean {
        val index = positions[unit.messageId] ?: return false
        return when (options.scope) {
            MaintenanceScope.AUTO, MaintenanceScope.ALL -> true
            MaintenanceScope.BEFORE -> index < anchor
            MaintenanceScope.MESSAGE -> index == anchor || unit.messageId in selected
            MaintenanceScope.PHASE -> validPhase && when {
                anchor < current -> index in phaseStart..anchor
                else -> beforeCut(index, unit)
            }
            MaintenanceScope.BATCHES -> beforeCut(index, unit)
        }
    }
}

internal fun List<UIMessage>.withOmissions(omitted: Set<OmittedBlock>): List<UIMessage> {
    if (omitted.isEmpty()) return this
    val byId = omitted.groupBy { it.source.messageId }
    return map { message ->
        val marks = byId[message.id] ?: return@map message
        message.copy(parts = message.parts.mapIndexed { index, part ->
            val mark = marks.singleOrNull { it.source.index == index && it.source.version == message.blockVersion(index) }
            if (mark == null) part else part.withOmission(mark.bytes)
        })
    }
}

internal fun ContextHistory.omitting(targets: List<AttachmentSize>): ContextHistory {
    if (targets.isEmpty()) return this
    if (original.firstOrNull()?.originalSite != null) {
        val omitted = targets.map {
            val source = ContextSource(it.messageId, it.partIndex, byId.getValue(it.messageId).blockVersion(it.partIndex))
            OmittedBlock(source, it.bytes)
        }
        return copy(state = state.copy(omitted = state.omitted + omitted))
    }
    val byMessage = targets.groupBy { it.messageId }
    return copy(original = original.map { message ->
        byMessage[message.id]?.let { message.omitAttachments(it) } ?: message
    })
}

/** Explicit public projection: no messages, part versions, paths, tool names/arguments, notes or model settings. */
@Serializable
data class MaintenanceRow(
    val messageId: Uuid,
    val number: Int,
    val phase: Boolean,
    val cuts: List<Int>,
    val trim: Int,
    val handoff: Int,
    val references: Int = 0,
    val folded: Int = 0,
    val indexed: Int = 0,
    val retainedTools: Map<String, Int> = emptyMap(),
)

@Serializable
data class MaintenancePreview(
    val version: String,
    val reason: String,
    val before: Int,
    val estimatedNetTokens: Long,
    val shortfall: Long?,
    val requiresModel: Boolean,
    val summaryInput: Int?,
    val attachments: Int,
    val reused: Int,
    val canApply: Boolean,
    val counts: Map<String, Int>,
    val rows: List<MaintenanceRow>,
    val nextOffset: Int? = null,
    val indexedCalls: Int = 0,
    val tools: ManualTools? = null,
    val readBack: Boolean = false,
    val target: Int? = null,
    val limitation: String? = null,
    val feedback: ManualFeedback? = null,
    val lastDeferred: String? = null,
)

internal fun MaintenancePlan.preview(
    model: Model?,
    requestKey: String?,
    offset: Int = 0,
    limit: Int = Int.MAX_VALUE,
): MaintenancePreview {
    val history = window.history
    val options = checkNotNull(window.manual).options
    val phases = history.work.addressablePhases
    val trims = (targets.map { it.messageId } + attachments.map { it.messageId }).groupingBy { it }.eachCount()
    val replaced = decisions.asSequence().filter { it.value == MaintenanceDecision.HANDOFF }
        .groupingBy { it.key.messageId }.eachCount()
    val changed = targets.groupBy { it.messageId }
    val retained = decisions.entries.filter { it.value != MaintenanceDecision.TRIM && it.value != MaintenanceDecision.HANDOFF &&
        history.units(it.key.messageId)[it.key.index].batch != null }.groupBy { it.key.messageId }
    val rows = history.modelBranch.drop(offset).take(limit).map { message ->
        val cuts = if (message.role == MessageRole.ASSISTANT && message.parts.any { it is UIMessagePart.Tool }) {
            ContextPlanner.completedPrefixes(history, message.id, window.keepSteps).map { it.throughParts }
        } else emptyList()
        val local = changed[message.id].orEmpty()
        MaintenanceRow(message.id, history.position(message) + 1, message.id in phases, cuts,
            trims[message.id] ?: 0, replaced[message.id] ?: 0, local.count { !it.foldCall },
            local.count { it.foldCall && !it.compact }, local.count { it.compact },
            retained[message.id].orEmpty().groupingBy { it.value.name }.eachCount())
    }
    val shortfall = options.target(window.before)?.takeIf { options.sizeGoal }?.let {
        (window.before.toLong() - it - estimatedNetTokens).coerceAtLeast(0L)
    }
    val version = fingerprint(buildString {
        append(history.maintenanceVersion(model, requestKey)).append(':').append(JsonInstant.encodeToString(options))
        append(':').append(estimatedNetTokens).append(':').append(handoff?.inputTokens).append(':').append(handoff?.slices)
        for (entry in reused) append(":s:${entry.id}")
        for (entry in candidate.state.decisionReferences - history.state.decisionReferences) {
            append(":d:${entry.source}:${entry.anchor}:${entry.version}")
        }
        for (step in targets) append(":t:${step.messageId}:${step.partIndex}:${step.foldCall}:${step.compact}")
        if (options.indexReads) for (group in candidate.readIndexes) append(":g:${group.ref}")
        for (item in attachments) append(":a:${item.messageId}:${item.partIndex}:${item.bytes}")
    })
    val canApply = requiresModel || candidate !== history
    val explanation = if (canApply) reason ?: "manual" else skipReason ?: reason ?: "sufficient"
    return MaintenancePreview(version, explanation, window.before, estimatedNetTokens,
        shortfall, requiresModel, handoff?.inputTokens, attachments.size,
        reused.size + decisions.values.count { it == MaintenanceDecision.REUSED },
        canApply, decisions.values.groupingBy { it.name }.eachCount(),
        rows, (offset + rows.size).takeIf { it < history.modelBranch.size }, targets.count { it.compact },
        inspection?.summary, target = window.requested?.takeIf { options.sizeGoal }?.coerceAtLeast(0),
        limitation = when {
            (shortfall ?: 0) <= 0 -> null
            handoff != null -> "single_handoff"
            options.onlyTools || intent == MaintenanceIntent.TRIM_ONLY -> "tools_only"
            else -> skipReason ?: deferred ?: "no_safe_range"
        })
}

internal fun MaintenancePreview.requireApproval(options: MaintenanceOptions, confirmed: String, confirmModel: Boolean) {
    if (version != confirmed) throw ContextStateException("STALE_MAINTENANCE", "维护范围或目标已变化，请重新预览")
    if (requiresModel && options.intent != MaintenanceIntent.HANDOFF && !confirmModel) {
        throw ContextStateException("CONFIRM_MODEL", "本次整理需要调用模型，请先确认")
    }
}
