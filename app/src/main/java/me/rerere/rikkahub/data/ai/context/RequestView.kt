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
    return ContextHistory(original, state.copy(
        checkpoints = state.checkpoints.map { if (it.id in ids) it.copy(expanded = expanded) else it },
        trimmed = state.trimmed - restore,
    ))
}

/** Classify the allowed originals, not the last model's references. Only propose restoring active
 * evidence; never expand every old stage just because the new window is bigger. */
internal fun ContextHistory.restoreActive(window: ProtectionWindow): ContextHistory {
    val applied = stages.filter { it.reversible && it.applied }
    val refs = state.trimmed.filterTo(mutableSetOf()) { ref ->
        if (ref.manual || ref.owner != null || ref.messageId in state.excludedMessages) return@filterTo false
        val unit = units(ref.messageId).getOrNull(ref.partIndex) ?: return@filterTo false
        (unit.covered || unit.representation == Representation.REFERENCE) && unit.part.callId == ref.toolCallId &&
            (ref.version == null || ref.version == unit.part.version())
    }
    val originals = view(applied, expanded = true, refs)
    if (originals === this) return this
    val demand = originals.materialUses(window.batches)
    fun active(id: Uuid, index: Int) = demand[id to index] == MaterialUse.ACTIVE && !originals.units(id)[index].covered
    val wanted = applied.filter { stage ->
        stage.replaced.orEmpty().any { slice ->
            slice.parts.any { units(slice.messageId)[it].covered && active(slice.messageId, it) }
        }
    }
    // A folded parallel call must be restored with its siblings or its replay shape could change.
    fun TrimmedOutput.batch() = originals.units(messageId)[partIndex].batch
    val batches = refs.filter { active(it.messageId, it.partIndex) }.mapTo(mutableSetOf()) { it.batch() }
    return view(wanted, expanded = true, refs.filterTo(mutableSetOf()) { it.batch() in batches })
}

/** Reuse an existing handoff before paying for another one. Current protections always win. */
internal fun ContextHistory.reuseStages(window: ProtectionWindow, relax: Boolean): ContextHistory {
    val current = modelBranch.getOrNull(window.current)?.id
    val live = modelBranch.lastOrNull()?.id
    val reusable = stages.filter { stage ->
        stage.reversible && !stage.applied && stage.replaced.orEmpty().all { slice ->
            slice.messageId != current && slice.messageId !in window.kept && slice.parts.all { index ->
                val unit = units(slice.messageId)[index]
                !unit.covered && !unit.hard && !(slice.messageId == live && unit.batch in window.batches) &&
                    (relax || slice.messageId !in window.recent && unit.batch !in window.batches &&
                        window.material(unit) != MaterialUse.ACTIVE)
            }
        }
    }
    return view(reusable, expanded = false)
}
