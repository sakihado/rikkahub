package me.rerere.ui.diagnostics

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import java.util.concurrent.atomic.AtomicInteger

/** Only numeric measurements and fixed labels. No user-supplied strings, node keys or chat state. */
enum class RenderPart { MESSAGE, MARKDOWN, STEPS, TOOL_JSON, TABLE_NATURAL, TABLE_FIXED }

class RenderSpan(
    val part: RenderPart,
    val startNs: Long,
    val durationNs: Long,
    val instance: Int,
    val count: Int,
    val index: Int = -1,
    val streaming: Boolean = false,
    val firstVisible: Int = -1,
    val lastVisible: Int = -1,
    val scrolling: Boolean = false,
    val atMs: Long = wallTime(startNs),
)

class RenderFrame(
    val startNs: Long,
    val durationNs: Long,
    val inputNs: Long,
    val animationNs: Long,
    val layoutNs: Long,
    val drawNs: Long,
    val deadlineNs: Long,
    val droppedReports: Int,
    val atMs: Long = wallTime(startNs),
)

// Align at capture, not at query: the monotonic clock need not include subsequent deep sleep.
private fun wallTime(ns: Long) = System.currentTimeMillis() - (System.nanoTime() - ns) / 1_000_000L

/** Snapshot copies references only. Filtering, grouping and formatting happen on the reader. */
private class Ring<T : Any>(capacity: Int) {
    private val slots = MutableList<T?>(capacity) { null }
    private var next = 0
    private var closed = false

    @Synchronized fun add(value: T) {
        if (closed) return
        slots[next] = value
        next = (next + 1) % slots.size
    }

    fun snapshot(): List<T> = synchronized(this) { ArrayList(slots) }.filterNotNull()

    @Synchronized fun close() {
        closed = true
        slots.fill(null)
    }
}

class RenderRecording(frameCapacity: Int = 24_000, spanCapacity: Int = 4_096) {
    private val frames = Ring<RenderFrame>(frameCapacity)
    private val spans = Ring<RenderSpan>(spanCapacity)
    private val serial = AtomicInteger()
    private val startedNs = System.nanoTime()

    fun nextInstance(): Int = serial.incrementAndGet()
    fun frames() = frames.snapshot()
    fun spans() = spans.snapshot()
    fun frame(frame: RenderFrame) {
        if (frame.startNs >= startedNs && frame.durationNs > 0) frames.add(frame)
    }

    fun finish(
        part: RenderPart, startNs: Long, instance: Int, count: Int,
        index: Int = -1, streaming: Boolean = false, list: LazyListState? = null,
    ) {
        val elapsed = System.nanoTime() - startNs
        if (elapsed >= MIN_SPAN_NS || part == RenderPart.TABLE_NATURAL || part == RenderPart.TABLE_FIXED) {
            // This is the last published viewport, not proof of prefetch. Never observe it in layout.
            val span = if (list == null) {
                RenderSpan(part, startNs, elapsed, instance, count, index, streaming)
            } else Snapshot.withoutReadObservation {
                val visible = list.layoutInfo.visibleItemsInfo
                RenderSpan(
                    part, startNs, elapsed, instance, count, index, streaming,
                    visible.firstOrNull()?.index ?: -1, visible.lastOrNull()?.index ?: -1, list.isScrollInProgress,
                )
            }
            spans.add(span)
        }
    }

    internal fun close() {
        frames.close()
        spans.close()
    }

    companion object {
        const val MIN_SPAN_NS = 250_000L
    }
}

object RenderDiagnostics {
    // Changed only from local settings. A new recording never receives an old window's callbacks.
    var active by mutableStateOf<RenderRecording?>(null)
        private set

    fun setEnabled(enabled: Boolean) {
        val previous = active
        if (enabled == (previous != null)) return
        active = if (enabled) RenderRecording() else null
        previous?.close()
    }
}

/** Inclusive child measure, not composition or placement. No additional layout node when disabled. */
@Composable
fun Modifier.renderMeasure(
    part: RenderPart,
    count: Int,
    index: Int = -1,
    streaming: Boolean = false,
    list: LazyListState? = null,
): Modifier {
    val recording = RenderDiagnostics.active ?: return this
    val instance = remember(recording) { recording.nextInstance() }
    return layout { measurable, constraints ->
        val start = System.nanoTime()
        val child = measurable.measure(constraints)
        recording.finish(part, start, instance, count, index, streaming, list)
        layout(child.width, child.height) { child.placeRelative(0, 0) }
    }
}
