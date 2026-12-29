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
        trimmed = state.trimmed - restore,
    ))
}

/** Classify the allowed originals, not the last model's references. Only propose restoring active
 * evidence; never expand every old stage just because the new window is bigger. */
internal fun ContextHistory.restoreActive(window: ProtectionWindow, room: Int): ContextHistory {
    val applied = stages.filter { it.reversible && it.applied }
    val refs = state.trimmed.filterTo(mutableSetOf()) { ref ->
        if (ref.manual || ref.owner != null || ref.messageId in state.excludedMessages) return@filterTo false
        val unit = units(ref.messageId).getOrNull(ref.partIndex) ?: return@filterTo false
        (unit.covered || unit.representation == Representation.REFERENCE) && unit.part.callId == ref.toolCallId &&
            (ref.version == null || ref.version == byId.getValue(ref.messageId).blockVersion(ref.partIndex))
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
    val batches = refs.groupBy { it.batch() }.values.filter { group -> group.any { active(it.messageId, it.partIndex) } }
    if (wanted.size + batches.size <= 1) return view(wanted, expanded = true, batches.flatten().toSet())

    // A medium window may fit just a subset. Pack whole stages and batches, newest first, without
    // recompiling once per item. The caller still measures the resulting request including attachments.
    var remaining = room.toLong()
    fun fits(tokens: Long): Boolean {
        if (tokens > remaining) return false
        remaining -= tokens
        return true
    }
    val expanded = wanted.asReversed().filter { stage ->
        fits(stage.replaced.orEmpty().sumOf { slice ->
            slice.parts.sumOf { index -> originals.units(slice.messageId)[index].tokens.toLong() }
        })
    }
    val next = view(expanded, expanded = true)
    val restored = mutableSetOf<TrimmedOutput>()
    val newest = compareByDescending<List<TrimmedOutput>> { position(byId.getValue(it.first().messageId)) }
        .thenByDescending { it.first().partIndex }
    for (group in batches.sortedWith(newest)) {
        if (group.any { next.units(it.messageId)[it.partIndex].covered }) continue
        // Covered parts are already included in the cost of the expanded stage.
        val tokens = group.sumOf { ref ->
            if (units(ref.messageId)[ref.partIndex].covered) 0L
            else originals.units(ref.messageId)[ref.partIndex].tokens.toLong()
        }
        if (fits(tokens)) restored += group
    }
    return next.view(emptyList(), expanded = true, restore = restored)
}

/** Reuse an existing handoff before paying for another one. Current protections always win. */
internal fun ContextHistory.reuseStages(window: ProtectionWindow, relax: Boolean): ContextHistory {
    val current = modelBranch.drop(window.current).filter { it.role == me.rerere.ai.core.MessageRole.USER }.map { it.id }
    val live = modelBranch.lastOrNull()?.id
    val reusable = stages.filter { stage ->
        stage.reversible && !stage.applied && stage.replaced.orEmpty().all { slice ->
            slice.messageId !in current && slice.parts.all { index ->
                val unit = units(slice.messageId)[index]
                window.allows(unit) && !unit.covered && !unit.hard && !(slice.messageId == live && unit.batch in window.batches) &&
                    (relax || slice.messageId !in window.recent && unit.batch !in window.batches &&
                        !window.protectsActive(unit))
            }
        }
    }
    return view(reusable, expanded = false)
}
