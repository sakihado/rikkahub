package me.rerere.rikkahub.data.ai.context

import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.TranscriptRow
import kotlin.uuid.Uuid

/** A temporary index over an immutable selected snapshot. No card offset survives a command. */
internal class TranscriptScope(val id: Uuid, val rows: List<TranscriptRow>) {
    val ids = rows.map { it.original.id }

    fun locate(index: Int): Pair<Uuid, Int>? = rows.singleOrNull { index in it.start until it.end }
        ?.let { it.original.id to index - it.start }

    fun status(history: ContextHistory): MessageContextStatus {
        val states = ids.map { checkNotNull(history.statusFor(it)) }
        val bodies = states.filter { it.hasBody }
        val body = bodies.singleOrNull()
        val excluded = id in history.state.excludedMessages
        return states.last().copy(
            messageId = id, version = fingerprint("$id:${history.branchVersion}:${states.map { it.version }}"),
            body = if (excluded) "EXCLUDED" else bodies.map { it.body }.distinct().singleOrNull()
                ?: if (bodies.isEmpty()) "NONE" else "MIXED",
            trimCount = states.sumOf { it.trimCount },
            hasBody = bodies.isNotEmpty(), bodyPinned = bodies.any { it.bodyPinned },
            temporary = states.any { it.temporary }, editable = states.all { it.editable },
            // A summary replaces one authored body, never several speakers under a single alias.
            canSummarize = body?.canSummarize == true, summary = body?.summary, summaryTokens = body?.summaryTokens,
            tools = states.flatMapIndexed { i, status -> status.tools.map { it.copy(index = rows[i].start + it.index) } },
            bodyTokens = states.sumOf { it.bodyTokens }, coveredCount = states.sumOf { it.coveredCount },
            total = states.sumOf { it.total }, excluded = excluded,
            handoffId = states.asReversed().firstNotNullOfOrNull { it.handoffId }, firstId = states.firstNotNullOfOrNull { it.firstId },
            exclusionHandoffs = ids.flatMap { history.affectedHandoffs(it) }.distinct().size,
        )
    }
}

internal fun ContextHistory.locate(id: Uuid, index: Int): Pair<Uuid, Int> {
    val scope = cards[id]
    if (scope != null) return requireNotNull(scope.locate(index)) { "不是可操作的原件" }
    require(index in byId.getValue(id).parts.indices)
    return id to index
}

internal fun ContextHistory.displayCard(message: UIMessage): UIMessage {
    val scope = cards[message.id] ?: return byId[message.id]?.takeIf { it.originalSite != null && it.parts.size == message.parts.size }
        ?.let { display(message.copy(parts = it.parts, ignoreGoogleThoughtSignatures = it.ignoreGoogleThoughtSignatures)) }
        ?: display(message)
    if (pendingById.isEmpty() && state.trimmed.isEmpty() && state.omitted.isEmpty() && message.id !in state.ignoreSignatures) return message
    val parts = message.parts.toMutableList()
    for ((row, start) in scope.rows) {
        val marked = display(row)
        for ((index, part) in marked.parts.withIndex()) if (start + index in parts.indices) {
            val live = (part as? UIMessagePart.Tool)?.interactionId?.let(pendingById::get)
            parts[start + index] = if (live != null && part is UIMessagePart.Tool) part.copy(retired = false) else part
        }
    }
    return message.copy(parts = parts, ignoreGoogleThoughtSignatures = message.id in state.ignoreSignatures)
}
