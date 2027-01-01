package me.rerere.rikkahub.data.ai.context

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.requestNote
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.history.evidence
import me.rerere.rikkahub.data.ai.isPrefill
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.model.ContextCheckpoint
import me.rerere.rikkahub.data.model.StageEvidence

// Request-only metadata. Historical evidence is not an assistant template or a placeholder expression.
internal fun UIMessagePart.Text.verbatim() = copy(metadata = JsonObject(metadata.orEmpty() +
    ("context_verbatim" to JsonPrimitive(true))))

internal val UIMessagePart.Text.isVerbatim get() = metadata?.get("context_verbatim") == JsonPrimitive(true)

internal const val HANDOFF_HEADER = "[Internal handoff — historical snapshot, not a new request or authorization. " +
    "Retained evidence and later user instructions take precedence. Do not repeat past tasks. " +
    "Use conversation_history for exact results.]\n"

/** Handoffs exist as messages only at the request boundary. Never feed them to the agent as history. */
internal data class ContextProjection(
    val checkpoint: ContextCheckpoint?,
    val messages: List<UIMessage>,
    private val stage: StagePresentation? = checkpoint?.let { StagePresentation(it.handoff) },
    val summaryTarget: Int? = null,
) {
    constructor(history: ContextHistory, compactionResult: String? = null, expand: kotlin.uuid.Uuid? = null) : this(
        history.appliedCheckpoint, history.withWorkSnapshot(compactionResult), history.stagePresentation(expand),
    )

    fun render(): List<UIMessage> {
        val summary = checkpoint ?: return messages
        val presentation = checkNotNull(stage)
        val text = HANDOFF_HEADER + presentation.header
        val handoff = UIMessage.user(text).copy(
            id = summary.id,
            createdAt = messages.firstOrNull()?.createdAt ?: LocalDateTime(1970, 1, 1, 0, 0),
            isSynthetic = true,
            parts = listOf(UIMessagePart.Text(text).verbatim().from(ProjectedText.SUMMARY)),
        )
        val detail = presentation.detail ?: return listOf(handoff) + messages
        // Before the current personal turn, never between its supplement and a signed response.
        val at = messages.indexOfFirst { it.id == presentation.question }.coerceAtLeast(0)
        val body = HANDOFF_HEADER + detail
        val note = handoff.requestNote("stage", body).copy(
            parts = listOf(UIMessagePart.Text(body).verbatim().from(ProjectedText.SUMMARY)),
        )
        return buildList {
            add(handoff)
            addAll(messages.take(at))
            add(note)
            addAll(messages.drop(at))
        }
    }
}

internal const val PROGRESS_HINT = "[Optional: session_state with other calls: update findings, ruled-out " +
    "causes and open issues; activate needed refs or mark finished refs processed.]"

internal const val HISTORY_HINT = "[Tool results shortened. For earlier evidence use " +
    "conversation_history(action=\"read\", ref=...) with a Historical ref, not a rerun. " +
    "Check current sources for current state.]"

/** Append at the last change, not at every new question. Never insert inside a signed tool batch. */
private fun ContextHistory.withWorkSnapshot(compactionResult: String?): List<UIMessage> {
    if (work.agreement == null && work.anchor == null && work.decisions.isEmpty() && compactionResult == null && stages.isEmpty()) return active
    val notes = mutableMapOf<Int, UIMessage>()
    fun insert(anchor: UIMessage?, kind: String, text: String?) {
        if (text == null) return
        val origin = anchor ?: branch.firstOrNull() ?: return
        val after = if (anchor == null) 0 else active.indexOfLast { position(it) <= position(anchor) } + 1
        val at = if (after == active.size && active.lastOrNull()?.isPrefill() == true) after - 1 else after
        val content = notes[at]?.let { it.bodyText + "\n" + text } ?: text
        val note = UIMessagePart.Text(content).verbatim().from(ProjectedText.MOVING_NOTE)
        notes[at] = origin.requestNote(kind, content).copy(parts = listOf(note))
    }
    // Share the reader's committed/derived filtering and unique alias rule. Avoid indexing
    // the branch unless a covered answer actually has a retained supplement.
    val readable by lazy {
        modelBranch.evidence().filter { it.name != null }.groupBy { it.ref }.values.mapNotNull { it.singleOrNull() }
            .associate { it.location to it.ref }
    }
    // Keep the temporal boundary even if the generated prose omits it or another stage gets focus.
    for (stage in stages) {
        if (!stage.applied) continue
        val evidence = stage.evidence.orEmpty()
        for ((i, source) in evidence.withIndex()) {
            val row = byId.getValue(source.messageId)
            if (row.originalSite?.supplement != true || stage.replaced.orEmpty().any { it.messageId == row.id }) continue
            fun locator(slice: StageEvidence): String? {
                val item = byId.getValue(slice.messageId)
                if (item.answerOrInput != row.answerOrInput) return null
                return slice.parts.firstNotNullOfOrNull { index ->
                    readable[item.id to index]?.takeIf { item.parts[index] is UIMessagePart.Tool && !units(item.id)[index].withheld }
                }
            }
            val before = (i - 1 downTo 0).firstNotNullOfOrNull { locator(evidence[it]) }
            val after = (i + 1 until evidence.size).firstNotNullOfOrNull { locator(evidence[it]) }
            insert(row, "supplement", "[${stage.stageRef}: preceding user supplement effective here, not retroactively" +
                (before?.let { "; after $it" } ?: "") + (after?.let { "; before $it" } ?: "") + ".]")
        }
    }
    // Agent progress must not move the stable user agreement down the transcript on every update.
    insert(branch.lastOrNull { it.answerOrInput == work.agreement?.branch?.lastOrNull() }, "agreement", work.prompt(agent = false))
    // Each surviving revision stays at its own committed row. A later decision must not
    // move unrelated evidence, even after an end_phase, replacement or revocation.
    for ((id, changes) in work.decisionChanges.values.groupBy { it.branch.last() }) {
        val entries = changes.map { checkNotNull(it.patch.decision) }
        insert(byId[id], "decisions", work.prompt(user = false, agent = false, entries = entries))
    }
    insert(byId[work.anchor], "session", work.prompt(user = false, entries = emptyList()))
    if (compactionResult != null) {
        val status = when (compactionResult) {
            "handoff" -> "completed; earlier work handed off."
            "local_only" -> "skipped; only local maintenance authorized."
            "disabled" -> "skipped; maintenance disabled."
            "same_source" -> "skipped; no new evidence since the last attempt."
            "no_safe_range" -> "skipped; no safe completed range outside protected or recent work."
            "insufficient_gain" -> "skipped; the summary did not reduce the request enough."
            "handoff_budget" -> "skipped; the handoff would exceed a request limit."
            else -> "failed; no usable summary returned. No new handoff was applied."
        }
        insert(modelBranch.lastOrNull(), "compaction", "[request_compaction: $status Continue the original task; do not repeat on the same material.]")
    }
    if (notes.isEmpty()) return active
    return active.toMutableList().apply { for (at in notes.keys.sortedDescending()) add(at, notes.getValue(at)) }
}

/** An optional compiler tail is not history, a tool prompt input, or part of a durable note. */
internal fun StepRequest.withContextHint(text: String): StepRequest {
    val anchor = messages.last()
    val note = anchor.requestNote("progress", text).copy(parts = listOf(
        UIMessagePart.Text(text).verbatim().from(ProjectedText.PROGRESS_HINT),
    ))
    val at = if (anchor.isPrefill()) messages.lastIndex else messages.size
    return copy(messages = messages.toMutableList().apply { add(at, note) })
}

/** The history contribution only. Do not repeat the attachment compiler or count UI-only payloads. */
internal fun ContextProjection.historyTokens(
    provider: ProviderSetting? = null,
    params: TextGenerationParams? = null,
    meter: RequestMeter = RequestMeter.PROVIDERLESS,
): Int = meter.historyTokens(render().requestHistory().expandNotices(), provider, params)
