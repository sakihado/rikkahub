package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.ToolText
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.renderHistoryTrim
import me.rerere.rikkahub.data.ai.context.ProjectedText
import me.rerere.rikkahub.data.ai.context.from
import me.rerere.rikkahub.data.ai.history.historyRef

/** Apply the same projection for chat and handoff. Alias binding precedes any change of part coordinates. */
internal fun applyHistoryTrim(
    messages: List<UIMessage>,
    observe: ((UIMessage, Int, UIMessagePart) -> Unit)? = null,
): List<UIMessage> = messages.map { message ->
    message.renderHistoryTrim(
        fallback = { historyRef(message.id, it) },
        observe = observe?.let { notify -> { index, part -> notify(message, index, part) } },
        reference = { UIMessagePart.Text(it, toolText = ToolText.Reference).from(ProjectedText.REFERENCE) },
    )
}
