package me.rerere.rikkahub.data.ai.context

import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.HistoryInput
import me.rerere.rikkahub.data.model.HistoryOriginal
import me.rerere.rikkahub.data.model.LocalResult
import me.rerere.rikkahub.data.model.ModelResponse
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import kotlin.uuid.Uuid

/** Position is local to this immutable original. Resolving identity is not a visibility or access check. */
data class OriginalRef(
    val conversationId: Uuid,
    val candidateId: Uuid,
    val originalId: Uuid,
    val version: String,
    val block: Int? = null,
)

/** The reference must address exactly the bytes SQLite can retain, including malformed UTF-16 input. */
fun HistoryOriginal.encodedOriginal(): String = JsonInstant.encodeToString<HistoryOriginal>(this).replaceLoneSurrogates()

fun HistoryOriginal.version(): String = fingerprint(encodedOriginal())

fun Conversation.original(ref: OriginalRef): HistoryOriginal? {
    if (id != ref.conversationId) return null
    val candidate = messageNodes.asSequence().flatMap { it.candidates.orEmpty() }.singleOrNull { it.id == ref.candidateId }
    val original = candidate?.originals?.singleOrNull { it.id == ref.originalId } ?: return null
    if (ref.block != null) {
        val indices = when (original) {
            is HistoryInput -> original.parts.indices
            is ModelResponse -> original.blocks.indices
            is LocalResult -> original.output.indices
            else -> return null
        }
        if (ref.block !in indices) return null
    }
    return original.takeIf { it.version() == ref.version }
}
