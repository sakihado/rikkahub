package me.rerere.rikkahub.data.ai.context

import me.rerere.rikkahub.data.model.ContextCheckpoint
import me.rerere.rikkahub.data.model.TrimmedOutput
import kotlin.uuid.Uuid

/** Change only the presentation of validated sources on this branch, never the saved evidence. */
private fun ContextHistory.view(
    stages: List<ContextCheckpoint>,
    expanded: Boolean,
    restore: Set<TrimmedOutput> = emptySet(),
): ContextHistory {
    if (stages.isEmpty() && restore.isEmpty()) return this
    val ids = stages.mapTo(mutableSetOf()) { it.id }
    return copy(state = state.copy(
        checkpoints = state.checkpoints.map { if (it.id in ids) it.copy(expanded = expanded) else it },
        trimmed = (state.trimmed - restore) + restore.mapNotNull { it.undoFold() },
    ))
}

/** Classify the allowed originals, not the last model's references. Only propose restoring active
 * evidence; never expand every old stage just because the new window is bigger. */
internal fun ContextHistory.restoreActive(window: ProtectionWindow, room: Int, policy: ResourcePolicy): ContextHistory {
    val applied = stages.filter { it.reversible && it.applied }
    val refs = state.trimmed.filterTo(mutableSetOf()) { ref ->
        if (ref.manual || ref.indexed || ref.owner != null || ref.messageId in indexedRows || excluded(ref.messageId)) return@filterTo false
        val unit = units(ref.messageId).getOrNull(ref.partIndex) ?: return@filterTo false
        (unit.covered || unit.representation == Representation.REFERENCE) && unit.part.callId == ref.toolCallId &&
            (ref.version == null || ref.version == byId.getValue(ref.messageId).blockVersion(ref.partIndex))
    }
    val originals = view(applied, expanded = true, refs)
    if (originals === this) return this
    val demand = originals.facts.signals(window.batches)
    fun active(id: Uuid, index: Int): Boolean {
        // Reading an excerpt protects a present original. Only independent demand can expand it.
        val signals = demand[id to index].orEmpty() - UseSignal.RECALLED - UseSignal.RECENT_ACCESS
        return window.information.assess(signals) == MaterialUse.ACTIVE && !originals.units(id)[index].covered
    }
    val wanted = applied.filter { stage ->
        stage.replaced.orEmpty().any { slice ->
            slice.parts.any { units(slice.messageId)[it].covered && active(slice.messageId, it) }
        }
    }
    // A folded parallel call must be restored with its siblings or its replay shape could change.
    fun TrimmedOutput.batch() = originals.units(messageId)[partIndex].batch
    val batches = refs.groupBy { it.batch() }.values.filter { group -> group.any { active(it.messageId, it.partIndex) } }
    val stagesByOffer = wanted.associateBy { stage ->
        val cost = stage.replaced.orEmpty().sumOf { slice ->
            slice.parts.sumOf { index -> originals.units(slice.messageId)[index].tokens.toLong() }
        }
        Restoration(cost, stages.indexOf(stage), 0, stage = true)
    }
    val covering = stagesByOffer.flatMap { (offer, stage) ->
        stage.replaced.orEmpty().flatMap { slice -> slice.parts.map { (slice.messageId to it) to offer } }
    }.toMap()
    val groups = buildMap<Restoration, List<TrimmedOutput>> {
        for (batch in batches) {
            val required = mutableSetOf<Restoration>()
            var cost = 0L
            var eligible = true
            for (ref in batch) {
                val unit = units(ref.messageId)[ref.partIndex]
                if (unit.covered) {
                    val stage = covering[unit.key]
                    if (stage == null) eligible = false else required += stage
                } else cost += originals.units(ref.messageId)[ref.partIndex].tokens
            }
            if (eligible) {
                val first = batch.first()
                put(Restoration(cost, position(byId.getValue(first.messageId)), first.partIndex, false, required), batch)
            }
        }
    }
    val options = stagesByOffer.keys + groups.keys
    val selected = policy.restore(options.toList(), room).toSet()
    require(options.containsAll(selected) && selected.all { selected.containsAll(it.requires) })
    val expanded = view(selected.mapNotNull(stagesByOffer::get), expanded = true)
    val refsToRestore = selected.flatMap { groups[it].orEmpty() }.toSet()
    require(refsToRestore.none { expanded.units(it.messageId)[it.partIndex].covered })
    return expanded.view(emptyList(), expanded = true, restore = refsToRestore)
}

/** Reuse an existing handoff before paying for another one. Current protections always win. */
internal fun ContextHistory.reusableStages(window: ProtectionWindow, relax: Boolean): List<ContextCheckpoint> {
    val current = facts.inputs
    val live = modelBranch.lastOrNull()?.id
    return stages.filter { stage ->
        stage.reversible && !stage.applied && stage.replaced.orEmpty().all { slice ->
            slice.messageId !in current && slice.parts.all { index ->
                val unit = units(slice.messageId)[index]
                window.allows(unit) && !unit.covered && !unit.hard && !(slice.messageId == live && unit.batch in window.batches) &&
                    (relax || slice.messageId !in window.recent && unit.batch !in window.batches &&
                        !window.protectsActive(unit))
            }
        }
    }
}

internal fun ContextHistory.collapse(stage: ContextCheckpoint) = view(listOf(stage), expanded = false)

internal fun ContextHistory.reuseStages(window: ProtectionWindow, relax: Boolean) =
    view(reusableStages(window, relax), expanded = false)
