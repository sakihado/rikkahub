package me.rerere.rikkahub.data.ai.context

import me.rerere.rikkahub.data.model.CompletedBatch
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.history.committedForRecall
import me.rerere.rikkahub.data.model.ContextCheckpoint
import me.rerere.rikkahub.data.model.CoveredSlice
import me.rerere.rikkahub.data.model.StageEvidence
import kotlin.uuid.Uuid

/** Bind exactly the selected parts, not every message passed over by the planner. */
private fun UIMessage.stageVersion(indices: List<Int>): String? {
    val source = if (isSettledInterruptedText) this else committedForRecall() ?: return null
    if (indices.isEmpty() || indices.any { it !in source.parts.indices }) return null
    return fingerprint(buildString {
        append(role.name)
        for (i in indices) append(':').append(i).append(':').append(source.blockVersion(i))
    })
}

internal fun ContextHistory.batchRows(batch: CompletedBatch): List<UIMessage> {
    val end = modelPositions[batch.replyId] ?: return emptyList()
    val reply = modelBranch[end]
    if (reply.originalSite == null) return emptyList()
    return modelBranch.take(end + 1).takeLastWhile { it.answerOrInput == reply.answerOrInput }
}

internal fun ContextHistory.bindEvidence(slice: CoveredSlice): StageEvidence {
    val message = byId.getValue(slice.messageId)
    val body = if (slice.parts.any { units(message.id)[it].representation == Representation.SUMMARY }) {
        fingerprint(checkNotNull(summary(message)).text)
    } else null
    return StageEvidence(message.id, slice.parts, checkNotNull(message.stageVersion(slice.parts)), body)
}

internal fun ContextHistory.matchesStage(entry: ContextCheckpoint): Boolean {
    val evidence = entry.evidence ?: return false
    val replaced = entry.replaced
    if (entry.parentId != null || replaced.isNullOrEmpty()) return false
    var previous = -1
    for (source in evidence) {
        val message = byId[source.messageId] ?: return false
        if (excluded(message.id) || position(message) <= previous ||
            message.stageVersion(source.parts) != source.version) return false
        if (source.summaryVersion != null && summary(message)?.text?.let(::fingerprint) != source.summaryVersion) return false
        previous = position(message)
    }
    val inputs = evidence.associateBy { it.messageId }
    entry.batch?.let { batch ->
        val row = byId[batch.replyId] ?: return false
        if (row.originalSite != null) {
            if (row.originalSite?.questionId != batch.userId || batch.throughParts != row.parts.size) return false
            val observed = batchRows(batch).filter { it.originalSite?.supplement == true }.map { it.id }
            if (observed != evidence.map { it.messageId }.filter { byId[it]?.originalSite?.supplement == true }) return false
        }
        if (batch.userId !in inputs || inputs[batch.replyId]?.parts?.lastOrNull() != batch.throughParts - 1) return false
    }
    return replaced.all { slice -> inputs[slice.messageId]?.parts == slice.parts }
}

/** A fork changes local URLs. Never rebind an already stale version or require an unrelated skipped row. */
internal fun ContextCheckpoint.forkStage(originals: Map<Uuid, UIMessage>, copies: Map<Uuid, UIMessage>): ContextCheckpoint? {
    val rebound = checkNotNull(evidence).map { source ->
        if (originals[source.messageId]?.stageVersion(source.parts) != source.version) return null
        source.copy(version = copies[source.messageId]?.stageVersion(source.parts) ?: return null)
    }
    return copy(evidence = rebound, covered = covered.filter { it.id in copies })
}

/** Old cards include their parents. A stage is a single independent card, even when made out of order. */
internal fun ContextHistory.sourceSlices(entry: ContextCheckpoint): List<CoveredSlice> {
    entry.evidence?.let { return it.map { source -> CoveredSlice(source.messageId, source.parts) } }
    return checkpoints.takeWhile { it.id != entry.id }.filter { it.evidence == null }.flatMap { it.slices() } + entry.slices()
}
