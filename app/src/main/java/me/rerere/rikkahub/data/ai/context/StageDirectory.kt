package me.rerere.rikkahub.data.ai.context

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.committedForRecall
import me.rerere.rikkahub.data.ai.history.evidence
import me.rerere.rikkahub.data.model.ContextCheckpoint
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

internal const val STAGE_LOOKUP = "Historical stages: conversation_history handoff(stage=index or s:…) for the directory or summary; " +
    "search(stage=s:…) for original refs.\n"

// An edited card keeps its UI identity, but a page of the old summary must not resolve as the new one.
internal val ContextCheckpoint.stageRef get() = "s:${fingerprint("$id:$handoff").take(20)}"

internal fun ContextHistory.stage(ref: String) = checkNotNull(stages.singleOrNull { it.stageRef == ref }) {
    "Stage unavailable or ambiguous on this branch"
}

/** A stored lookup is a copy, not a new source. Recheck it against the request's visible originals,
 * including non-stage reads and search hits. Keep the protocol pair; never edit the transcript. */
internal class HistoryReceipts(private val history: ContextHistory) {
    private val stages by lazy { history.stages.mapTo(mutableSetOf()) { it.stageRef } }
    private val visible by lazy {
        val refs = mutableSetOf<String>()
        val ambiguous = mutableSetOf<String>()
        for (item in history.modelBranch.evidence(textParts = true)) {
            if (!refs.add(item.ref)) ambiguous += item.ref
            item.outputRef?.let { if (!refs.add(it)) ambiguous += it }
        }
        refs.apply { removeAll(ambiguous) }
    }

    private fun JsonObject.field(name: String) = (this[name] as? JsonPrimitive)?.content

    private fun hasStage(ref: String?) = ref == null || ref == "index" || ref in stages ||
        ref.startsWith("g:") && history.readIndexes.singleOrNull { it.ref == ref } != null

    private fun valid(row: JsonObject): Boolean {
        if (!hasStage(row.field("stage"))) return false
        row.field("ref")?.let { if (it !in visible) return false }
        row.field("call_ref")?.let { if (it !in visible) return false }
        row.field("output_ref")?.let { if (it !in visible) return false }
        // These handoff excerpts have no versioned ref of their own.
        fun message() = history.modelBranch.firstOrNull { it.id.toString() == row.field("message") }
        fun matches(value: String?, key: String = "text"): Boolean {
            val text = row.field(key) ?: return false
            return value != null && (value == text || text.endsWith('…') && value.startsWith(text.dropLast(1)))
        }
        return when (row.field("kind")) {
            "checkpoint" -> "stage" in row || matches(history.baseline?.handoff)
            "summary" -> matches(message()?.let { history.summary(it)?.text })
            "document" -> message()?.committedForRecall()?.parts?.any {
                it is UIMessagePart.Document && matches(it.fileName.substringAfterLast('/').substringAfterLast('\\'), "name")
            } == true
            else -> true
        }
    }

    fun project(call: UIMessagePart.Tool): UIMessagePart.Tool {
        if (!call.isExecuted || !call.isLocallyOwned) return call
        val args = call.inputAsJson() as? JsonObject
        val stage = args?.field("stage")
        val text = (call.output.singleOrNull() as? UIMessagePart.Text)?.text
        val page = text?.let { runCatching { JsonInstant.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val rows = page?.let { (it["records"] ?: it["results"]) as? JsonArray }
        // A read must identify the current version in its receipt. Its input can be a
        // legacy address, never use that alone to certify an old copied page.
        val read = args?.field("action") == "read" || page?.field("action") == "read"
        if ((!read || page?.field("ref") != null) && hasStage(stage) && (page == null || valid(page)) &&
            rows.orEmpty().all { it is JsonObject && valid(it) }) return call
        return call.copy(input = "{}", output = listOf(UIMessagePart.Text("[Historical lookup no longer available.]")))
    }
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
    val question = questionText.take(1024)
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

/** Keep the multi-stage directory independent of which stage the current question selects.
 * If there is no safe late turn boundary, retain the original front placement. */
internal class StagePresentation(val header: String, val detail: String? = null, val question: Uuid? = null)

internal fun ContextHistory.stagePresentation(expand: Uuid? = null): StagePresentation? {
    val applied = stages.filter { it.applied }
    val focus = applied.firstOrNull { it.id == expand } ?: relevantStage(applied) ?: return baseline?.let { StagePresentation(it.handoff) }
    val question = if (applied.size > 1) facts.question else null
    val detail = "[Stage ${focus.stageRef}]\n${focus.handoff}"
    val header = buildString {
        baseline?.let { appendLine("[Legacy baseline]\n${it.handoff}") }
        append(STAGE_LOOKUP)
        val directory = if (question != null) applied else applied.filterNot { it.id == focus.id }
        if (directory.size > 23) appendLine("${directory.size - 23} earlier entries in index")
        for (stage in directory.takeLast(23)) appendLine("${stage.stageRef} ${stage.stageTitle()}")
        if (question == null) append(detail)
    }
    return StagePresentation(header, detail.takeIf { question != null }, question)
}
