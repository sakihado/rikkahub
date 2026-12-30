package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.TrimmableStepSize
import me.rerere.rikkahub.data.ai.requestHistory

/** Rebuild the index for this projection. A broken run yields smaller, differently
 * versioned scopes or falls back to ordinary per-call records. A locator grants nothing. */
internal fun ContextHistory.visibleIndexes(): List<RoutineIndex> {
    if (state.trimmed.none { it.indexed }) return emptyList()
    return branch.routineIndexes { id, i ->
        val unit = units(id)[i]
        !excluded(id) && unit.folded && unit.intent?.indexed == true && unit.intent.manual
    }
}

internal fun ContextHistory.readGroup(ref: String) = checkNotNull(readIndexes.singleOrNull { it.ref == ref }) {
    "Read group unavailable or ambiguous on this branch"
}

/** Only an explicit local maximal trim may offer this representation. Compare the
 * actual current view to ONE marker, even for already referenced or folded records. */
internal suspend fun ProtectionWindow.compactReads(
    provider: ProviderSetting?,
    params: TextGenerationParams,
    meter: RequestMeter,
): List<List<TrimmableStepSize>> {
    if (manual?.options?.compactReads != true) return emptyList()
    val runs = history.branch.routineIndexes { id, i ->
        val unit = history.units(id)[i]
        allows(unit) && !soft(unit.batch) && history.facts.trimAllowed(unit, compact = true) && history.facts.canFold(unit)
    }
    val current = history.active.associateBy { it.id }
    return runs.mapNotNull { group ->
        // Existing indexes can connect new reads. Only offer changed responses, and
        // charge each old locator once, not its hidden calls (or their full outputs).
        val changes = group.slices.filterNot { it.messageId in history.indexedRows }
        if (changes.isEmpty()) return@mapNotNull null
        val before = group.slices.map { history.indexedRows[it.messageId]?.first ?: it.messageId }
            .distinct().map(current::getValue).requestHistory()
        val after = listOf(group.marker(history.byId.getValue(group.first)))
        val tokens = meter.historyTokens(before, provider, params).toLong() - meter.historyTokens(after, provider, params)
        if (tokens <= 0) return@mapNotNull null
        val bytes = meter.estimateHistoryBytes(before, provider, params).bytes - meter.estimateHistoryBytes(after, provider, params).bytes
        if (bytes <= 0) return@mapNotNull null
        changes.flatMap { slice ->
            slice.parts.map { i ->
                val unit = history.units(slice.messageId)[i]
                val call = unit.part as UIMessagePart.Tool
                val first = slice == changes.first() && i == 0
                val size = (call.output.single() as UIMessagePart.Text).text.toByteArray().size.toLong()
                TrimmableStepSize(slice.messageId, history.modelPositions.getValue(slice.messageId), i, call.toolCallId,
                    call.stepIndex, call.toolName, size, if (first) bytes else 0, unit.representation == Representation.REFERENCE,
                    foldCall = true, savedTokens = if (first) tokens else 0, changes = true, compact = true)
            }
        }
    }
}
