package me.rerere.rikkahub.data.model

/** Keep a failure ledger addressable for diagnostics, but don't render an empty answer
 * toolbar or export a fictitious utterance. Keep sibling controls for a failed regeneration. */
internal val MessageNode.attemptOnly: Boolean get() {
    val candidate = candidates?.singleOrNull() ?: return false
    return candidate.execution != null && candidate.settlement != null &&
        candidate.originals.none { it is ModelResponse } && currentMessage.parts.isEmpty()
}
