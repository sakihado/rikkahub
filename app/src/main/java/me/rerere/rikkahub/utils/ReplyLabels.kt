package me.rerere.rikkahub.utils

import android.content.Context
import me.rerere.ai.ui.AssistantStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.ReplyMark
import me.rerere.ai.util.executionState
import me.rerere.rikkahub.data.model.visibleMarks

internal fun ReplyMark.title(context: Context): String {
    if (draft) return context.getString(R.string.agent_draft)
    val prefix = when (after) {
        null -> null
        AssistantStopReason.AWAITING_APPROVAL -> R.string.agent_resumed_approval
        AssistantStopReason.STEP_LIMIT -> R.string.agent_resumed_pause
        else -> R.string.agent_resumed
    }
    return listOfNotNull(prefix?.let { context.getString(it) }, label ?: context.getString(R.string.agent_unknown_source))
        .joinToString(" · ")
}

internal val UIMessagePart.Tool.labelResource: Int get() = when (executionState()) {
    "UNKNOWN" -> R.string.agent_unknown
    "ANSWERED" -> R.string.agent_answered
    "DENIED" -> R.string.agent_denied
    "NOT_EXECUTED" -> R.string.agent_not_run
    "PENDING" -> R.string.agent_pending
    "RETURNED" -> R.string.agent_result
    else -> R.string.agent_open
}

/** Keep copying text only. Do not inject labels into TTS, translation, edits or model input. */
internal fun UIMessage.copyText(context: Context): String {
    val marks = visibleMarks()
    if (marks.isEmpty()) return toText()
    return buildList {
        var cursor = 0
        parts.forEachIndexed { index, part ->
            if (part !is UIMessagePart.Text || part.text.isBlank()) return@forEachIndexed
            val before = cursor
            while (cursor < marks.size && marks[cursor].start <= index) cursor++
            if (cursor > before) add("[${marks[cursor - 1].title(context)}]")
            add(part.text)
        }
    }.joinToString("\n")
}
