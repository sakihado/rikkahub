package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.evidence
import me.rerere.rikkahub.data.model.ContextCheckpoint
import me.rerere.rikkahub.utils.JsonInstant

internal const val STAGE_LOOKUP = "Historical stages: conversation_history handoff(stage=index or s:…) for the directory or summary; " +
    "search(stage=s:…) for original refs.\n"

// An edited card keeps its UI identity, but a page of the old summary must not resolve as the new one.
internal val ContextCheckpoint.stageRef get() = "s:${fingerprint("$id:$handoff").take(20)}"

internal fun ContextHistory.stage(ref: String) = checkNotNull(stages.singleOrNull { it.stageRef == ref }) {
    "Stage unavailable or ambiguous on this branch"
}

/** Stored lookups can outlive the source. Preserve protocol pairing, not a stale summary or index. */
internal fun UIMessagePart.Tool.stageReceipt(visible: Set<String>): UIMessagePart.Tool {
    if (!isExecuted || !isLocallyOwned) return this
    val args = inputAsJson() as? JsonObject ?: return this
    val ref = (args["stage"] as? JsonPrimitive)?.content
    val valid = when {
        ref != null && ref != "index" -> ref in visible
        args["action"] != JsonPrimitive("handoff") -> true
        else -> {
            val text = (output.singleOrNull() as? UIMessagePart.Text)?.text ?: return this
            val page = runCatching { JsonInstant.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return this
            val rows = (page["records"] ?: page["results"]) as? JsonArray ?: return this
            rows.none { row ->
                val stage = ((row as? JsonObject)?.get("stage") as? JsonPrimitive)?.content
                stage != null && stage !in visible
            }
        }
    }
    return if (valid) this else copy(output = listOf(UIMessagePart.Text("[Historical stage no longer available.]")))
}

/** A title is derived from the current summary, never a second persisted copy of a user's text. */
internal fun ContextCheckpoint.stageTitle(): String = handoff.lineSequence().map { it.trim() }
    .firstOrNull { it.isNotBlank() && !it.startsWith('#') && it != "[Context Handoff]" }
    .orEmpty().take(80).dropLastWhile { it.isHighSurrogate() }

private val topic = Regex("[a-zA-Z0-9_.-]{3,}|[\u3400-\u9fff]{2,}")

/** Prefer a named stage or active source, then a topic in the question. Fall back to transcript order,
 * not creation order: compacting an old chapter today does not make it the current task. */
internal fun ContextHistory.relevantStage(candidates: List<ContextCheckpoint> = stages): ContextCheckpoint? {
    if (candidates.size < 2) return candidates.lastOrNull()
    val question = modelBranch.lastOrNull { it.role == MessageRole.USER }?.bodyText.orEmpty().take(1024)
    val newest = candidates.asReversed()
    if ("s:" in question) newest.firstOrNull { it.stageRef in question }?.let { return it }
    if (work.active.isNotEmpty()) {
        val active = modelBranch.evidence(textParts = work.active.any { it.startsWith("p:") })
            .filter { it.ref in work.active || it.outputRef in work.active }
            .map { it.source() }.toList()
        newest.firstOrNull { entry -> entry.evidence.orEmpty().any { slice -> active.any {
            it.messageId == slice.messageId && (it.partIndex == null || it.partIndex in slice.parts)
        } } }?.let { return it }
    }
    val terms = topic.findAll(question).flatMap { match ->
        if (match.value.first().code > 127) match.value.windowed(2) else listOf(match.value)
    }.distinct().take(32).toList()
    return newest.firstOrNull { entry ->
        val text = entry.handoff.take(2048)
        terms.any { text.contains(it, ignoreCase = true) }
    } ?: candidates.last()
}

/** Render one compact directory and at most one expanded independent stage. The legacy rolling
 * baseline is separate: it cannot be reconstructed from individual historical phases. */
internal fun ContextHistory.handoffText(): String? {
    val applied = stages.filter { it.applied }
    val focus = relevantStage(applied) ?: return baseline?.handoff
    return buildString {
        baseline?.let { appendLine("[Legacy baseline]\n${it.handoff}") }
        append(STAGE_LOOKUP)
        val others = applied.filterNot { it.id == focus.id }
        if (others.size > 23) appendLine("${others.size - 23} earlier entries in index")
        for (stage in others.takeLast(23)) appendLine("${stage.stageRef} ${stage.stageTitle()}")
        append("[Stage ${focus.stageRef}]\n${focus.handoff}")
    }
}
