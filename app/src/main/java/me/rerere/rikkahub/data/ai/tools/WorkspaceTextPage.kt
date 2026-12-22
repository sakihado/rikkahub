package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.history.MAX_TOOL_OUTPUT_CHARS

/** Count real lines once; retain only the candidate page's end indices, not a copy of every line. */
internal fun workspaceTextPage(path: String, text: String, offset: Int, limit: Int): String {
    require(offset > 0 && limit > 0) { "offset and limit must be positive" }
    var start = 0
    var cursor = 0
    var total = 0
    val ends = mutableListOf<Int>()
    while (cursor < text.length) {
        while (cursor < text.length && text[cursor] != '\n' && text[cursor] != '\r') cursor++
        if (cursor < text.length) {
            if (text[cursor++] == '\r' && text.getOrNull(cursor) == '\n') cursor++
        }
        total++
        if (total < offset) {
            start = cursor
        } else if (ends.size < limit && cursor - start <= MAX_TOOL_OUTPUT_CHARS) {
            ends += cursor
        }
    }

    fun page(count: Int): String = buildJsonObject {
        val endLine = minOf(offset - 1, total) + count
        val oversized = count == 0 && offset <= total
        val hasMore = !oversized && endLine < total
        put("path", path)
        put("startLine", offset)
        put("endLine", endLine)
        put("totalLines", total)
        put("hasMore", hasMore)
        if (hasMore) put("nextOffset", endLine + 1)
        // Never split, silently skip, or loop back to a single line that cannot fit in any page.
        if (oversized) put("error", "Line $offset exceeds the JSON page budget. Use workspace_shell to read a smaller range.")
        put("text", if (count == 0) "" else text.substring(start, ends[count - 1]))
    }.toString()

    // JSON escaping, path length and UTF-8 expansion all count. A byte bound also satisfies
    // HistoryArchive's UTF-16 character bound. Serialize the common (single page) case just once.
    var high = ends.size
    val candidate = page(high)
    if (candidate.toByteArray().size <= MAX_TOOL_OUTPUT_CHARS) return candidate
    var low = 0
    while (low + 1 < high) {
        val mid = (low + high) / 2
        if (page(mid).toByteArray().size <= MAX_TOOL_OUTPUT_CHARS) low = mid else high = mid
    }
    val result = page(low)
    require(result.toByteArray().size <= MAX_TOOL_OUTPUT_CHARS) { "Path exceeds the JSON page budget" }
    return result
}
