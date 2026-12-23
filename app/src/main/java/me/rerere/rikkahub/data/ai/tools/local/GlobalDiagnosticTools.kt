package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.DEBUG_RENDER_TOOL_NAME
import me.rerere.ui.diagnostics.RenderDiagnostics
import me.rerere.ui.diagnostics.RenderFrame
import me.rerere.ui.diagnostics.RenderRecording
import me.rerere.ui.diagnostics.RenderSpan
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** App-wide, read-only tools. Session grants never confer this capability. */
internal fun globalDiagnosticTools(options: List<LocalToolOption>, stillAllowed: () -> Boolean): List<Tool> {
    if (LocalToolOption.GlobalDiagnostics !in options) return emptyList()
    return listOf(renderTool(stillAllowed))
}

private fun renderTool(stillAllowed: () -> Boolean) = Tool(
    name = DEBUG_RENDER_TOOL_NAME,
    description = """
        Read app-wide render samples, not a chat target. Cannot enable recording. Views: summary,
        slow_frames (slowest first; overlapping component spans are timing hints, not proven causes),
        components (by peak cost), events (most recent first). Optional sinceMs inclusive / untilMs
        exclusive are Unix milliseconds. limit 1-20. Frame phases are Android window metrics;
        component times include nested work: never sum parent and child. Instance numbers identify
        one mount or parse, not a message ID. Visible range is the last published viewport, not proof
        of prefetch. Counts: message parts, Markdown UTF-16 units,
        steps, tool output parts or table cells including headers. No content or conversation IDs.
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(buildJsonObject {
            putJsonObject("view") {
                put("type", "string")
                putJsonArray("enum") { views.forEach { add(JsonPrimitive(it)) } }
            }
            for (key in listOf("sinceMs", "untilMs", "limit")) putJsonObject(key) { put("type", "integer") }
        })
    },
    isReadOnly = true,
    execute = { input ->
        val result = withContext(Dispatchers.Default) {
            val recording = RenderDiagnostics.active
            when {
                !stillAllowed() -> denied
                recording == null -> disabled
                input !is JsonObject -> invalid
                else -> {
                    val report = renderReport(recording, input)
                    when {
                        !stillAllowed() -> denied
                        RenderDiagnostics.active !== recording -> disabled
                        else -> report
                    }
                }
            }
        }
        listOf(UIMessagePart.Text(result))
    },
)

private const val denied = """{"error":"global_diagnostics_not_authorized"}"""
private const val disabled = """{"error":"recording_unavailable","hint":"Enable Render diagnostics in Settings and reproduce the issue."}"""
private const val invalid = """{"error":"invalid_arguments"}"""
private val views = listOf("summary", "slow_frames", "components", "events")
private fun ms(ns: Long) = (ns / 1_000L) / 1000.0

internal fun renderReport(recording: RenderRecording, args: JsonObject): String {
    if (args.keys.any { it !in setOf("view", "sinceMs", "untilMs", "limit") } ||
        args.values.any { it !is JsonPrimitive || it.contentOrNull == null }
    ) return invalid
    val view = args["view"]?.let { (it as JsonPrimitive).content } ?: "summary"
    fun number(key: String) = (args[key] as? JsonPrimitive)?.longOrNull
    val since = if ("sinceMs" in args) number("sinceMs") ?: return invalid else 0L
    val endExclusive = if ("untilMs" in args) number("untilMs") ?: return invalid else Long.MAX_VALUE
    val limit = if ("limit" in args) (args["limit"] as JsonPrimitive).intOrNull ?: return invalid else 10
    if (view !in views || since < 0 || endExclusive <= since || limit !in 1..20) return invalid

    val now = System.currentTimeMillis()
    val clock = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
    fun time(atMs: Long) = clock.format(Instant.ofEpochMilli(atMs))
    val frames = recording.frames().filter { it.atMs in since until endExclusive }
    val spans = recording.spans().filter { it.atMs in since until endExclusive }
    fun spanJson(span: RenderSpan) = buildJsonObject {
        put("atMs", span.atMs)
        put("local", time(span.atMs))
        put("part", span.part.name)
        put("ms", ms(span.durationNs))
        put("instance", span.instance)
        put("count", span.count)
        if (span.index >= 0) {
            put("index", span.index)
            put("scrolling", span.scrolling)
            if (span.firstVisible >= 0) {
                put("firstVisible", span.firstVisible)
                put("lastVisible", span.lastVisible)
            }
        }
        if (span.streaming) put("streaming", true)
    }
    fun frameJson(frame: RenderFrame) = buildJsonObject {
        put("atMs", frame.atMs)
        put("local", time(frame.atMs))
        put("ms", ms(frame.durationNs))
        if (frame.deadlineNs > 0) put("deadlineMs", ms(frame.deadlineNs))
        if (frame.inputNs >= 0) put("inputMs", ms(frame.inputNs))
        if (frame.animationNs >= 0) put("animationMs", ms(frame.animationNs))
        if (frame.layoutNs >= 0) put("layoutMs", ms(frame.layoutNs))
        if (frame.drawNs >= 0) put("drawMs", ms(frame.drawNs))
        val overlaps = spans.filter {
            it.startNs < frame.startNs + frame.durationNs && frame.startNs < it.startNs + it.durationNs
        }
        put("overlapCount", overlaps.size)
        putJsonArray("longestOverlaps") {
            overlaps.sortedByDescending { it.durationNs }.take(5).forEach { add(spanJson(it)) }
        }
    }
    val slow = frames.filter { it.durationNs > (it.deadlineNs.takeIf { d -> d > 0 } ?: 16_666_667L) }
    return buildJsonObject {
        put("view", view)
        put("nowMs", now)
        put("zone", clock.zone.id)
        put("frames", frames.size)
        put("slowFrames", slow.size)
        put("fallbackDeadlineMs", 16.667)
        put("droppedReports", frames.sumOf { it.droppedReports.toLong() })
        put("spans", spans.size)
        put("nonTableMinMs", ms(RenderRecording.MIN_SPAN_NS))
        frames.minOfOrNull { it.atMs }?.let { put("firstFrameMs", it) }
        spans.minOfOrNull { it.atMs }?.let { put("firstSpanMs", it) }
        when (view) {
            "summary" -> if (frames.isNotEmpty()) {
                val durations = frames.map { it.durationNs }.sorted()
                put("p50Ms", ms(durations[(durations.size * 50 - 1) / 100]))
                put("p95Ms", ms(durations[(durations.size * 95 - 1) / 100]))
                put("p99Ms", ms(durations[(durations.size * 99 - 1) / 100]))
                put("maxMs", ms(durations.last()))
            }
            "slow_frames" -> putJsonArray("slowest") {
                slow.sortedByDescending { it.durationNs }.take(limit).forEach { add(frameJson(it)) }
            }
            "events" -> putJsonArray("events") {
                spans.sortedByDescending { it.startNs }.take(limit).forEach { add(spanJson(it)) }
            }
            "components" -> putJsonArray("components") {
                spans.groupBy { it.part }.values.sortedByDescending { group -> group.maxOf { it.durationNs } }
                    .take(limit).forEach { group ->
                        add(buildJsonObject {
                            put("samples", group.size)
                            put("peak", spanJson(group.maxBy { it.durationNs }))
                        })
                    }
            }
        }
    }.toString()
}
