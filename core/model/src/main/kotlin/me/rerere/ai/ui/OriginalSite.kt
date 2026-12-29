package me.rerere.ai.ui

import kotlin.uuid.Uuid

/** UIMessage.id is the immutable input, response or settlement ID, not the answer ID.
 * Block numbers are local to that original. A call's visible version also depends on its joins. */
data class OriginalSite(
    val candidateId: Uuid,
    val questionId: Uuid?,
    val stepId: Uuid? = null,
    val personal: Boolean = false,
    val receipts: Map<Int, String> = emptyMap(),
) {
    val supplement get() = personal && questionId != null
}
