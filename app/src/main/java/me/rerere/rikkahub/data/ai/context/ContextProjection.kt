package me.rerere.rikkahub.data.ai.context

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.requestNote
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.isPrefill
import me.rerere.rikkahub.data.ai.requestHistory
import me.rerere.rikkahub.data.model.ContextCheckpoint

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
    private val summaryText: String? = checkpoint?.handoff,
) {
    constructor(history: ContextHistory, compactionResult: String? = null, remind: Boolean = false) : this(
        history.appliedCheckpoint, history.withWorkSnapshot(compactionResult, remind), history.handoffText(),
    )

    fun render(): List<UIMessage> {
        val summary = checkpoint ?: return messages
        val text = HANDOFF_HEADER + checkNotNull(summaryText)
        val handoff = UIMessage.user(text).copy(
            id = summary.id,
            createdAt = messages.firstOrNull()?.createdAt ?: LocalDateTime(1970, 1, 1, 0, 0),
            isSynthetic = true,
            parts = listOf(UIMessagePart.Text(text).verbatim().from(ProjectedText.SUMMARY)),
        )
        return listOf(handoff) + messages
    }
}

internal const val PROGRESS_HINT = "[Optional: if useful, save findings, ruled-out causes and open questions " +
    "via session_state alongside the next independent calls. No reply needed.]"

/** Append at the last change, not at every new question. Never insert inside a signed tool batch. */
private fun ContextHistory.withWorkSnapshot(compactionResult: String?, remind: Boolean): List<UIMessage> {
    if (work.agreement == null && work.anchor == null && work.decisions.isEmpty() && !remind && compactionResult == null) return active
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
    // Agent progress must not move the stable user agreement down the transcript on every update.
    insert(branch.lastOrNull { it.answerOrInput == work.agreement?.branch?.lastOrNull() }, "agreement", work.prompt(agent = false))
    // Updating progress must not move or rewrite an earlier, still valid decision snapshot.
    insert(byId[work.decisionAnchor], "decisions", work.prompt(user = false, agent = false, decisions = true))
    insert(byId[work.anchor], "session", work.prompt(user = false, decisions = false))
    if (remind) insert(modelBranch.lastOrNull(), "progress", PROGRESS_HINT)
    if (compactionResult != null) {
        val status = when (compactionResult) {
            "handoff" -> "completed; earlier work handed off."
            "local_only" -> "skipped; only local maintenance authorized."
            "disabled" -> "skipped; maintenance disabled."
            "same_source" -> "skipped; no new evidence since the last attempt."
            "no_safe_range" -> "skipped; no safe completed range outside protected or recent work."
            "handoff_budget" -> "skipped; the handoff would exceed a request limit."
            else -> "failed; no usable summary returned. No new handoff was applied."
        }
        insert(modelBranch.lastOrNull(), "compaction", "[request_compaction: $status Continue the original task; do not repeat on the same material.]")
    }
    if (notes.isEmpty()) return active
    return active.toMutableList().apply { for (at in notes.keys.sortedDescending()) add(at, notes.getValue(at)) }
}

/** The history contribution only. Do not repeat the attachment compiler or count UI-only payloads. */
internal fun ContextProjection.historyTokens(
    provider: ProviderSetting? = null,
    params: TextGenerationParams? = null,
    meter: RequestMeter = RequestMeter.PROVIDERLESS,
): Int = meter.historyTokens(render().requestHistory().expandNotices(), provider, params)
