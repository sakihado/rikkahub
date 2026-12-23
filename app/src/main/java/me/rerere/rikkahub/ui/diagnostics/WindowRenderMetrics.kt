package me.rerere.rikkahub.ui.diagnostics

import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import me.rerere.ui.diagnostics.RenderDiagnostics
import me.rerere.ui.diagnostics.RenderFrame

@Composable
internal fun WindowRenderMetrics(window: Window) {
    val recording = RenderDiagnostics.active ?: return
    DisposableEffect(window, recording) {
        val thread = HandlerThread("RenderMetrics").apply { start() }
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
            // Read the reused platform object in this callback; do not retain the window or metrics.
            recording.frame(
                RenderFrame(
                    startNs = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
                    durationNs = metrics.getMetric(FrameMetrics.TOTAL_DURATION),
                    inputNs = metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION),
                    animationNs = metrics.getMetric(FrameMetrics.ANIMATION_DURATION),
                    layoutNs = metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION),
                    drawNs = metrics.getMetric(FrameMetrics.DRAW_DURATION),
                    deadlineNs = if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.DEADLINE) else -1L,
                    droppedReports = dropped,
                )
            )
        }
        window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
        onDispose {
            window.removeOnFrameMetricsAvailableListener(listener)
            thread.quitSafely()
        }
    }
}
