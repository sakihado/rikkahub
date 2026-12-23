package me.rerere.rikkahub.service

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.local.globalDiagnosticTools
import me.rerere.rikkahub.data.ai.tools.local.renderReport
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.ui.diagnostics.RenderDiagnostics
import me.rerere.ui.diagnostics.RenderFrame
import me.rerere.ui.diagnostics.RenderPart
import me.rerere.ui.diagnostics.RenderRecording
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlobalDiagnosticsTest {
    private val option = LocalToolOption.GlobalDiagnostics
    private fun frame(start: Long, ms: Long) = RenderFrame(
        start, ms * 1_000_000L, 1_000_000L, 0, 0, 0, 8_333_333L, 0,
    )

    private fun report(recording: RenderRecording, args: String = "{}") =
        JsonInstant.parseToJsonElement(renderReport(recording, JsonInstant.parseToJsonElement(args).jsonObject)).jsonObject

    @Test
    fun `global tool group is separate, opt in and revocable`() = runTest {
        assertTrue(globalDiagnosticTools(Assistant().localTools) { true }.isEmpty())
        assertTrue(globalDiagnosticTools(listOf(LocalToolOption.SessionDiagnostics)) { true }.isEmpty())
        val stored = JsonInstant.encodeToString(Assistant.serializer(), Assistant(localTools = listOf(option)))
        val restored = JsonInstant.decodeFromString(Assistant.serializer(), stored)
        var allowed = true
        val tool = globalDiagnosticTools(restored.localTools) { allowed }.single()
        assertEquals("debug_render", tool.name)
        assertTrue(tool.name in allDebugTools)
        assertTrue(tool.isReadOnly)
        suspend fun read() = (tool.execute(JsonObject(emptyMap())).single() as UIMessagePart.Text).text
        assertTrue(read().contains("recording_unavailable"))
        try {
            RenderDiagnostics.setEnabled(true)
            val old = checkNotNull(RenderDiagnostics.active)
            old.frame(frame(System.nanoTime(), 31))
            assertTrue(read().contains("\"frames\":1"))
            allowed = false
            assertTrue(read().contains("not_authorized"))
            RenderDiagnostics.setEnabled(false)
            RenderDiagnostics.setEnabled(true)
            old.frame(frame(System.nanoTime(), 35))
            old.finish(RenderPart.TABLE_FIXED, System.nanoTime(), 1, 5)
            assertTrue(old.frames().isEmpty() && old.spans().isEmpty())
            assertTrue(checkNotNull(RenderDiagnostics.active).frames().isEmpty())
        } finally {
            RenderDiagnostics.setEnabled(false)
        }
    }

    @Test
    fun `bounded histories and correlated timings never add nested spans to total`() {
        val r = RenderRecording(frameCapacity = 2, spanCapacity = 2)
        val t = System.nanoTime()
        r.frame(frame(t, 90))
        r.frame(frame(t, 6))
        r.frame(frame(t, 12))
        r.finish(RenderPart.TABLE_FIXED, t, 1, 7)
        r.finish(RenderPart.TABLE_NATURAL, t, 2, 100)
        r.finish(RenderPart.TABLE_FIXED, t, 2, 100)
        val summary = report(r)
        assertEquals("2", summary["frames"].toString())
        assertEquals("1", summary["slowFrames"].toString())
        assertEquals("12.0", summary["maxMs"].toString())
        val frame = report(r, """{"view":"slow_frames"}""")["slowest"]!!.jsonArray.single().jsonObject
        assertEquals("12.0", frame["ms"].toString())
        assertEquals("2", frame["overlapCount"].toString())
        assertTrue(frame["longestOverlaps"]!!.jsonArray.all { it.jsonObject["instance"].toString() == "2" })
        assertEquals(2, report(r, """{"view":"components"}""")["components"]!!.jsonArray.size)
        assertEquals(1, report(r, """{"view":"events","limit":1}""")["events"]!!.jsonArray.size)
        assertEquals("0", report(r, """{"untilMs":1}""")["frames"].toString())
        for (arg in listOf("\"limit\":21", "\"sinceMs\":5,\"untilMs\":2", "\"target\":\"d1\"", "\"view\":[]")) {
            assertEquals("invalid_arguments", report(r, "{$arg}")["error"]?.jsonPrimitive?.content)
        }
    }
}
