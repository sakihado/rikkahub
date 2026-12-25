package me.rerere.rikkahub.data.ai.history

import java.io.Reader
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val MAX_READ_CHARS = 16_000
private const val CHUNK_SIZE = 16_384
private const val RADIUS = 240

internal data class HistoryPage(val offset: Int, val content: String, val hasMore: Boolean)
internal data class HistoryMatch(val offset: Int, val matchOffset: Int, val line: Int, val snippet: String)

/** A single pass over inline text, an archive, or the original call header followed by its archive. */
internal class HistoryText(private val prefix: String, private val archive: Reader? = null) {
    private fun chunks() = sequence {
        for (start in prefix.indices step CHUNK_SIZE) {
            yield(prefix.substring(start, start + minOf(CHUNK_SIZE, prefix.length - start)))
        }
        if (archive != null) {
            val buffer = CharArray(CHUNK_SIZE)
            while (true) {
                val count = archive.read(buffer)
                if (count <= 0) break
                yield(String(buffer, 0, count))
            }
        }
    }

    // Count CRLF as one terminator even across chunks. Keep both code units on the preceding line.
    private class Lines {
        private var line = 1
        private var cr = false
        fun consume(c: Char): Int {
            if (cr && c != '\n') line++
            cr = c == '\r'
            return if (c == '\n') line++ else line
        }
    }

    suspend fun page(
        offset: Int,
        limit: Int,
        startLine: Int = 1,
        endLine: Int = Int.MAX_VALUE,
        tail: Boolean = false,
    ): HistoryPage {
        val lines = Lines()
        val text = StringBuilder()
        var position = 0
        for (chunk in chunks()) {
            currentCoroutineContext().ensureActive()
            if (startLine == 1 && endLine == Int.MAX_VALUE && position + chunk.length <= offset) {
                position += chunk.length
                continue
            }
            for (c in chunk) {
                val line = lines.consume(c)
                if (line > endLine) return HistoryPage(position - text.length, text.toString(), false)
                if (position >= offset && line >= startLine) {
                    if (text.length == limit) {
                        val start = position - text.length
                        if (c.isLowSurrogate() && text.last().isHighSurrogate()) text.setLength(text.length - 1)
                        require(text.isNotEmpty()) { "Increase limit to fit a Unicode character" }
                        return HistoryPage(start, text.toString(), true)
                    }
                    if (text.isEmpty() && c.isLowSurrogate()) {
                        require(tail) { "Offset splits a UTF-16 surrogate pair" }
                        require(limit > 1) { "Increase limit to fit a Unicode character" }
                    } else text.append(c)
                }
                position++
            }
        }
        return HistoryPage(position - text.length, text.toString(), false)
    }

    /** Delay starts near a chunk boundary until we have the whole match and its right context. */
    suspend fun search(query: String, emit: (HistoryMatch) -> Boolean) {
        val lines = Lines()
        var window = ""
        var base = 0
        var scanned = 0
        var nextMatch = 0
        for (chunk in chunks() + "") {
            currentCoroutineContext().ensureActive()
            window += chunk
            val stop = if (chunk.isEmpty()) window.length else (window.length - query.length - RADIUS).coerceAtLeast(0)
            var cursor = scanned - base
            while (cursor < stop) {
                val at = window.indexOf(query, maxOf(cursor, nextMatch - base), ignoreCase = true)
                if (at !in cursor until stop) break
                while (cursor < at) lines.consume(window[cursor++])
                val line = lines.consume(window[cursor++])
                var start = (at - RADIUS).coerceAtLeast(0)
                var end = minOf(at + query.length + RADIUS, window.length)
                if (window[start].isLowSurrogate()) start++
                if (window[end - 1].isHighSurrogate()) end--
                if (!emit(HistoryMatch(base + start, base + at, line, window.substring(start, end)))) return
                nextMatch = base + at + query.length
            }
            while (cursor < stop) lines.consume(window[cursor++])
            scanned = base + stop
            val discard = (stop - RADIUS).coerceAtLeast(0)
            window = window.substring(discard)
            base += discard
        }
    }
}
