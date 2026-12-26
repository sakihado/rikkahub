package me.rerere.ai.provider

import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs

/** Request-local policy; never mutates stored signatures or the original message parts. */
data class ThoughtReplayContext(
    val currentOrigin: String? = null,
    val policy: GoogleCrossChannelThoughtPolicy = GoogleCrossChannelThoughtPolicy.PASSTHROUGH,
    val ignoreSignatures: Boolean = false,
) {
    /** A legacy passthrough setting may suppress a synthetic call placeholder. It is
     * never an override for a known origin mismatch or missing execution source. */
    fun isForeignOrUnknown(origin: String?): Boolean = ignoreSignatures ||
        currentOrigin != null && origin != currentOrigin &&
        (origin != null || policy != GoogleCrossChannelThoughtPolicy.PASSTHROUGH)

    // GenerateContent only. Transferred traces use the documented placeholder on the
    // leading call, not on every parallel sibling. Interactions has no such marker.
    fun callSignature(tool: UIMessagePart.Tool, first: Boolean): String? {
        val meta = tool.metadataAs<GoogleThoughtMetadata>()
        return if (isForeignOrUnknown(meta?.signatureOrigin)) {
            if (first) "skip_thought_signature_validator" else null
        } else meta?.thoughtSignature
    }

    fun forMessage(message: UIMessage): ThoughtReplayContext =
        if (message.ignoreGoogleThoughtSignatures) copy(ignoreSignatures = true) else this
}
