package me.rerere.ai.util

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.projectParts

/** Step boundaries are recorded by AgentLoop, not inferred from runs of adjacent calls. */
fun UIMessage.hasReliableSteps(): Boolean = parts.none { it is UIMessagePart.ServerTool } && hasLocalTimeline()

fun UIMessage.hasLocalTimeline(): Boolean {
    var step = -1
    var next = 0
    for ((index, part) in parts.withIndex()) {
        if (part !is UIMessagePart.Tool) continue
        val current = part.stepIndex ?: return false
        if (current < 0 || current < step || index < next || part.toolCallId.isBlank() ||
            part.followingPartCount !in 0 until parts.size - index) return false
        step = current
        next = index + 1 + part.followingPartCount
    }
    return true
}

private val presentationKeys = setOf("trimmed", "trimmed_bytes", "context_ref", "fold_call", "source")
private val textKeys = setOf("source", "context_source", "context_verbatim")
private val serverKeys = presentationKeys + setOf("server_tool_protocol", "server_tool_call", "server_tool_call_index",
    "server_tool_result", "server_tool_result_index")

private fun UIMessagePart.plainText() = this is UIMessagePart.Text && metadata.orEmpty().keys.all { it in textKeys }

private fun UIMessagePart.plainForServerPrefix(): Boolean = when (this) {
    is UIMessagePart.ServerTool -> canTrimServerTool() && metadata.orEmpty().keys.all { it in serverKeys }
    is UIMessagePart.Tool -> canTrimClientTool() && followingPartCount == 0 && metadata.orEmpty().keys.all { it in presentationKeys }
    else -> plainText()
}

/** Mixed transcripts retain call envelopes and every server block. Only a plain prefix
 * separated from the first server item by a complete local batch can be shortened. */
fun UIMessage.localPrefixLimit(): Int {
    val first = parts.indexOfFirst { it is UIMessagePart.ServerTool }
    if (first < 0) return parts.size
    if (committedPartCount != parts.size || !hasLocalTimeline() || parts.any { !it.plainForServerPrefix() }) return 0
    val prefix = parts.take(first).filterIsInstance<UIMessagePart.Tool>()
    val guard = prefix.lastOrNull()?.stepIndex ?: return 0
    return parts.indexOfFirst { it is UIMessagePart.Tool && it.stepIndex == guard }
}

/** Only replace a complete plain batch. Thinking, signatures and protocol tails belong to their own step. */
fun UIMessage.foldableBatches(tail: Boolean, eligible: (Int) -> Boolean): List<IntRange> {
    if (role != MessageRole.ASSISTANT || committedPartCount != null && committedPartCount != parts.size ||
        !hasReliableSteps()) return emptyList()
    val calls = parts.indices.filter { parts[it] is UIMessagePart.Tool }
    fun tool(i: Int) = parts[i] as UIMessagePart.Tool
    val groups = calls.groupBy { tool(it).stepIndex }.values.toList()
    val live = tail || stopReason == AssistantStopReason.RUNNING || stopReason == AssistantStopReason.AWAITING_APPROVAL
    var start = 0
    return buildList {
        for ((n, group) in groups.withIndex()) {
            val first = group.first()
            val last = group.last()
            val prefix = start until first
            start = last + 1 + tool(last).followingPartCount
            if (live && (committedPartCount == null || last == calls.last())) continue
            // Keep ordinary thinking verbatim; it is not a saving. Opaque reasoning metadata
            // (signatures, encrypted reasoning or structured details) locks its own step.
            if (last - first + 1 != group.size || prefix.any { i ->
                    val part = parts[i]
                    !part.plainText() && !(part is UIMessagePart.Reasoning && part.metadata.isNullOrEmpty())
                }) continue
            // Removing the result boundary would prepend receipt text to the next assistant
            // block. Do not put anything in front of a signed thought or a protocol-only part.
            val next = groups.getOrNull(n + 1)
            if ((start until (next?.first() ?: parts.size)).any { !parts[it].plainText() }) continue
            if (next?.any { i -> tool(i).followingPartCount != 0 ||
                    tool(i).metadata.orEmpty().keys.any { it !in presentationKeys } } == true) continue
            if (group.any { i ->
                    val part = tool(i)
                    !eligible(i) || !part.canTrimClientTool() || part.followingPartCount != 0 ||
                        part.metadata.orEmpty().keys.any { it !in presentationKeys }
                }) continue
            add(first..last)
        }
    }
}

/** No standalone rewrite in an interleaved server transcript, an open step or a signed chain. */
fun UIMessage.canReferenceServer(): Boolean = role == MessageRole.ASSISTANT &&
    stopReason != AssistantStopReason.RUNNING && stopReason != AssistantStopReason.AWAITING_APPROVAL &&
    (committedPartCount == null || committedPartCount == parts.size) &&
    parts.count { it is UIMessagePart.ServerTool } == 1 && parts.all {
        it.plainText() || it is UIMessagePart.ServerTool && it.canTrimServerTool() &&
            it.metadata.orEmpty().keys.all { key -> key in serverKeys }
    }

internal val UIMessagePart.foldRequested get() = isHistoryTrimmed() && metadata?.get("fold_call") == JsonPrimitive(true)

/** One line per original, one historical text block per folded step. Never orphan a parallel result. */
fun UIMessage.renderHistoryTrim(
    fallback: (UIMessagePart) -> String,
    reference: (String) -> UIMessagePart.Text = { UIMessagePart.Text(it) },
): UIMessage = renderHistoryTrim(fallback, reference, null)

fun UIMessage.renderHistoryTrim(
    fallback: (UIMessagePart) -> String,
    reference: (String) -> UIMessagePart.Text,
    observe: ((Int, UIMessagePart) -> Unit)?,
): UIMessage {
    if (parts.none { it.isHistoryTrimmed() }) {
        if (observe != null) parts.forEachIndexed(observe)
        return this
    }
    val folds = foldableBatches(tail = false) { parts[it].foldRequested }.associateBy { it.first }
    val origins = mutableListOf<Int?>()
    val rendered = buildList {
        var index = 0
        while (index < parts.size) {
            val group = folds[index]
            if (group != null) {
                origins.add(null)
                add(reference(group.joinToString("\n") { parts[it].historyMarker(fallback) }))
                if (observe != null) for (i in group) observe(i, last())
                index = group.last + 1
                continue
            }
            origins.add(index)
            val part = parts[index++]
            when {
                !part.isHistoryTrimmed() || part.foldRequested -> add(part)
                part is UIMessagePart.Tool && part.canTrimClientTool() -> {
                    val retained = part.metadata?.minus(setOf("trimmed", "trimmed_bytes", "context_ref", "fold_call"))
                    add(part.copy(output = listOf(reference(part.historyMarker(fallback))),
                        metadata = retained?.takeIf { it.isNotEmpty() }?.let(::JsonObject)))
                }
                part is UIMessagePart.ServerTool && canReferenceServer() -> {
                    origins[origins.lastIndex] = null
                    add(reference(part.historyMarker(fallback)))
                }
                else -> add(part)
            }
            observe?.invoke(index - 1, last())
        }
    }
    return projectParts(rendered, origins::get)
}

/** The existing conservative mixed-protocol restrictions apply across a whole answer, not
 * just inside each newly independent response. Never infer a batch from neighboring calls. */
data class ReplayLimits(val trim: Boolean, val fold: Boolean)

fun List<UIMessage>.originalReplayLimits(): Map<kotlin.uuid.Uuid, ReplayLimits> = buildMap {
    val answers = this@originalReplayLimits.filter { it.originalSite?.questionId != null }
        .groupBy { checkNotNull(it.originalSite).candidateId }
    for (rows in answers.values) {
        val firstServer = rows.indexOfFirst { row -> row.parts.any { it is UIMessagePart.ServerTool } }
        val mixed = firstServer >= 0 && rows.size > 1
        val guard = if (mixed && rows.all { row -> row.parts.all { it.plainForServerPrefix() } }) {
            rows.take(firstServer).indexOfLast { it.getTools().isNotEmpty() }
        } else -1
        for ((i, row) in rows.withIndex()) {
            val next = rows.getOrNull(i + 1)
            val boundary = next == null || next.parts.all { part ->
                part.plainText() || part is UIMessagePart.Tool && part.followingPartCount == 0 &&
                    part.metadata.orEmpty().keys.all { it in presentationKeys }
            }
            put(row.id, ReplayLimits(trim = !mixed || i < guard, fold = !mixed && boundary))
        }
    }
}
