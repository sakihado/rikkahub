package me.rerere.ai.ui

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed class UIMessageAnnotation {
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    @SerialName("url_citation")
    data class UrlCitation(
        val title: String,
        val url: String,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val scope: CitationScope? = null,
    ) : UIMessageAnnotation()
}

/** Providers report citations for an output, not necessarily for an individual text or tool.
 * Keep that half-open range on the citation itself; never guess from title or URL. */
@Serializable
data class CitationScope(val start: Int, val endExclusive: Int) {
    operator fun contains(index: Int) = index in start until endExclusive
}

/** Old whole-message links are usable only on an unambiguous, settled original. In particular,
 * older interrupted replies could persist annotations from an attempt that never committed. */
fun UIMessage.citationScope(link: UIMessageAnnotation.UrlCitation): CitationScope? {
    val end = committedPartCount ?: parts.size
    val scope = link.scope ?: run {
        if (end != parts.size || resumePoints.isNotEmpty() || executionSegments.size > 1 ||
            stopReason == AssistantStopReason.ERROR || stopReason == AssistantStopReason.CANCELLED ||
            stopReason == AssistantStopReason.TRUNCATED) return null
        CitationScope(0, end)
    }
    return scope.takeIf { it.start >= 0 && it.start < it.endExclusive && it.endExclusive <= end && end <= parts.size }
}

/** Freeze a legacy whole-message attribution before growing, cutting or interrupting the reply. */
fun UIMessage.committedAnnotations(): List<UIMessageAnnotation> {
    if (annotations.isEmpty()) return annotations
    return annotations.mapNotNull { link ->
        if (link !is UIMessageAnnotation.UrlCitation) return@mapNotNull null
        val scope = citationScope(link) ?: return@mapNotNull null
        if (link.scope == null) link.copy(scope = scope) else link
    }
}

/** The same source can be cited in multiple steps. Present it once, without internal coordinates. */
fun List<UIMessageAnnotation>.displayAnnotations(): List<UIMessageAnnotation> {
    if (isEmpty()) return this
    return map { link ->
        when (link) {
            is UIMessageAnnotation.UrlCitation -> if (link.scope == null) link else link.copy(scope = null)
        }
    }.distinct()
}

/** Summaries, receipts and cuts inside the cited output cannot inherit its links. Rebase the
 * surviving ranges so that subsequent projections (e.g. splitting out notices) work identically. */
internal fun UIMessage.projectedAnnotations(indices: IntArray): List<UIMessageAnnotation> {
    if (annotations.isEmpty()) return annotations
    val positions = IntArray(parts.size) { -1 }
    for ((i, original) in indices.withIndex()) if (original in positions.indices) positions[original] = i
    return annotations.mapNotNull { link ->
        if (link !is UIMessageAnnotation.UrlCitation) return@mapNotNull null
        val scope = citationScope(link) ?: return@mapNotNull null
        val start = positions[scope.start]
        if (start < 0 || (scope.start until scope.endExclusive).any { positions[it] != start + (it - scope.start) }) {
            return@mapNotNull null
        }
        link.copy(scope = CitationScope(start, start + (scope.endExclusive - scope.start)))
    }
}
