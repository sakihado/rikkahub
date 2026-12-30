package me.rerere.rikkahub.data.ai.history

import java.io.IOException
import kotlin.uuid.Uuid
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.CoveredSlice

private const val MAX_SEARCH_RESULTS = 20

class ConversationHistoryReader(
    private val toolOutputStore: ToolOutputStore,
    private val conversationId: Uuid,
    private val currentMessages: () -> List<UIMessage>,
) {
    suspend fun search(
        query: String,
        limit: Int = 10,
        offset: Int = 0,
        tool: String? = null,
        path: String? = null,
        callsOnly: Boolean = false,
        stage: (() -> List<CoveredSlice>)? = null,
    ): ConversationHistorySearch {
        val needle = query.trim()
        require(needle.length <= 512) { "Use a shorter search phrase (max 512 characters)" }
        require(stage != null || needle.isNotEmpty() || !tool.isNullOrBlank() || !path.isNullOrBlank()) { "Provide query, tool or path" }
        require(offset >= 0) { "Negative result offset" }
        val messages = currentMessages()
        val cap = limit.coerceIn(1, MAX_SEARCH_RESULTS)
        val hits = mutableListOf<ConversationHistoryHit>()
        var skip = offset
        var more = false
        val sources = stage?.invoke()
        for (item in messages.evidence(sources)) {
            currentCoroutineContext().ensureActive()
            // Previous recall results duplicate the evidence and can outlive its visibility.
            if (item.name == "conversation_history" || callsOnly && item.name == null) continue
            if (tool != null && item.name != tool || path != null && item.path?.contains(path) != true) continue
            val source by lazy { item.source() }
            fun hit(ref: String, match: HistoryMatch): Boolean {
                if (skip > 0) {
                    skip--
                    return true
                }
                if (hits.size >= cap) {
                    more = true
                    return false
                }
                hits += ConversationHistoryHit(ref, source, match.snippet, match.offset, match.matchOffset, match.line)
                return true
            }
            val text = item.text()
            if (needle.isEmpty()) {
                // Filter-only queries list calls, not every character or every matching file on disk.
                if (!hit(item.ref, HistoryMatch(0, 0, 1, text.take(240)))) break
                continue
            }
            HistoryText(text).search(needle) { hit(item.ref, it) }
            if (more) break
            val archive = item.archive ?: continue
            try {
                toolOutputStore.withArchive(conversationId, requireNotNull(archive.archiveId), archive.totalBytes) {
                    search(needle) { hit(requireNotNull(item.outputRef), it) }
                }
            } catch (_: IOException) {
                // A missing or damaged archive does not invalidate other evidence.
            }
            if (more) break
        }
        check(currentMessages() == messages && stage?.invoke() == sources) { "History changed during search" }
        return ConversationHistorySearch(hits, if (more) offset + hits.size else null)
    }

    suspend fun read(
        ref: String,
        offset: Int = 0,
        limit: Int = 8_000,
        startLine: Int = 1,
        endLine: Int = Int.MAX_VALUE,
        tail: Boolean = false,
    ): ConversationHistoryRead {
        require(startLine > 0 && endLine >= startLine) { "Invalid inclusive line range" }
        require(!tail || offset == 0 && startLine == 1 && endLine == Int.MAX_VALUE) { "Use tail without offset or lines" }
        val messages = currentMessages()
        // Neither an old provider call ID nor a short alias is guaranteed unique. Never choose the first match.
        val item = messages.evidence(textParts = ref.startsWith("p:")).singleOrNull { it.matches(ref) }
            ?: error("History ref is unavailable or ambiguous on this branch")
        val archive = item.archive
        val outputOnly = ref == item.outputRef || ref.startsWith("history://archive/")
        val prefix = if (outputOnly) "" else item.text()
        val total = prefix.length + (archive?.totalChars ?: 0)
        val cap = limit.coerceIn(1, MAX_READ_CHARS)
        val start = (if (tail) total - cap else offset).coerceIn(0, total)
        val page = if (archive == null) {
            HistoryText(prefix).page(start, cap, startLine, endLine, tail)
        } else {
            toolOutputStore.withArchive(conversationId, requireNotNull(archive.archiveId), archive.totalBytes, prefix) {
                page(start, cap, startLine, endLine, tail)
            }
        }
        // Reading a large archive can suspend. Re-check the live selection and exclusions before releasing data.
        check(currentMessages() == messages) { "History changed during read" }
        // Accept legacy coordinates, but bind the returned copy to a versioned, replayable alias.
        val canonical = if (outputOnly) checkNotNull(item.outputRef) else item.ref
        return ConversationHistoryRead(canonical, item.source(), total, page.offset, page.content, page.hasMore)
    }
}

data class ConversationHistorySearch(val hits: List<ConversationHistoryHit>, val nextOffset: Int?)

data class ConversationHistoryHit(
    val ref: String,
    val source: HistorySource,
    val snippet: String,
    val offset: Int,
    val matchOffset: Int,
    val line: Int,
)

data class ConversationHistoryRead(
    val ref: String,
    val source: HistorySource,
    val totalChars: Int,
    val offset: Int,
    val content: String,
    val hasMore: Boolean,
)
