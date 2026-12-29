package me.rerere.rikkahub.data.ai.context

import me.rerere.rikkahub.data.ai.history.HistoryEvidence
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/** Old tools are available to the evidence reader, never to protocol replay. In particular
 * a read-back copy, provider signature or notice isn't fresh evidence or a new instruction. */
internal fun UIMessage.importedBody(): UIMessage? {
    val body = parts.mapIndexedNotNull { index, part ->
        when (part) {
            is UIMessagePart.Text -> UIMessagePart.Text(part.text).verbatim()
            is UIMessagePart.Image, is UIMessagePart.Audio, is UIMessagePart.Video, is UIMessagePart.Document -> part
            is UIMessagePart.Tool -> {
                val answer = HistoryEvidence(this, index).userAnswer
                if (answer != null) {
                    UIMessagePart.Text("[Historical ask_user, not authorization]\n${part.input}\n$answer").verbatim()
                } else null
            }
            else -> null
        }
    }
    if (body.isEmpty()) return null
    return copy(parts = body, executionSegments = emptyList(), annotations = emptyList(),
        committedPartCount = body.size, ignoreGoogleThoughtSignatures = true)
}
