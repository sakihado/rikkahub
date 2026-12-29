package me.rerere.ai.ui

import java.security.MessageDigest
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** UIMessage.id is the immutable input, response or settlement ID, not the answer ID.
 * Block numbers are local to that original. A call's visible version also depends on its joins. */
data class OriginalSite(
    val candidateId: Uuid,
    val questionId: Uuid?,
    val stepId: Uuid? = null,
    val personal: Boolean = false,
    val receipts: Map<Int, String> = emptyMap(),
    // A reservation is neither an adopted empty response nor a failed request.
    val answerCursor: Boolean = false,
    val responseAt: Instant? = null,
    val replayGroup: String? = null,
    val inputView: String? = null,
) {
    val supplement get() = personal && questionId != null
}

/** A protocol question starts with an actual input (including delegated prompts), not a
 * generated note. Its ordered supplements extend, rather than replace, that question.
 * Keep a fixed-size witness, not another copy of the history on each tool step. */
data class ReplayQuestion(val last: Uuid, val group: String = last.toString()) {
    companion object {
        fun input(id: Uuid, previous: ReplayQuestion? = null, view: String? = null): ReplayQuestion {
            if (previous == null && view == null) return ReplayQuestion(id)
            val key = "${previous?.group}:$id:$view"
            return ReplayQuestion(id, MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).toHexString())
        }
    }
}
