package dev.skitracker

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.Insights
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.Span
import dev.skitracker.core.TrackPoint
import dev.skitracker.core.ZoomWindow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** The zoom of a screen's graphs. Graphs with the same axis share one, so they always line up. */
@Stable
internal class ChartZoom(window: ZoomWindow = ZoomWindow.FULL) {
    var window by mutableStateOf(window)
}

private val ChartZoomSaver = listSaver<ChartZoom, Double>(
    save = { listOf(it.window.start, it.window.end) },
    restore = { ChartZoom(ZoomWindow(it[0], it[1])) },
)

@Composable
internal fun rememberChartZoom(key: Any?): ChartZoom = rememberSaveable(key, saver = ChartZoomSaver) { ChartZoom() }

/**
 * Two fingers zoom and move the graph. One finger moves it sideways once it is zoomed in;
 * up and down always scrolls the page. Double-tap zooms in there, or back to the full view.
 */
internal fun Modifier.chartGestures(zoom: ChartZoom, leftInset: Dp, minWidth: Double): Modifier =
    pointerInput(zoom, leftInset, minWidth) {
        val left = leftInset.toPx()
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            var pinched = false
            var sideways = false
            var page = false
            var moved = Offset.Zero
            do {
                val ev = awaitPointerEvent()
                val plot = (size.width - left).coerceAtLeast(1f)
                val down = ev.changes.filter { it.pressed }
                if (down.size >= 2) {
                    pinched = true
                    val c = ev.calculateCentroid(useCurrent = true)
                    if (c != Offset.Unspecified) {
                        zoom.window = zoom.window
                            .pan(-ev.calculatePan().x.toDouble() / plot)
                            .zoom(ev.calculateZoom().toDouble(), ((c.x - left) / plot).toDouble(), minWidth)
                    }
                    ev.changes.forEach { if (it.positionChanged()) it.consume() }
                } else if (down.size == 1 && !page) {
                    val ch = down[0]
                    val d = ch.positionChange()
                    if (!pinched && !sideways) {
                        moved += d
                        val slop = viewConfiguration.touchSlop
                        if (!zoom.window.isFull && abs(moved.x) > slop && abs(moved.x) > abs(moved.y)) sideways = true
                        else if (abs(moved.y) > slop) page = true
                    }
                    // A finger left over from a pinch keeps moving the graph, so the page doesn't jump.
                    if (pinched || sideways) {
                        zoom.window = zoom.window.pan(-d.x.toDouble() / plot)
                        if (ch.positionChanged()) ch.consume()
                    }
                }
            } while (ev.changes.any { it.pressed })
        }
    }.pointerInput(zoom, leftInset, minWidth) {
        val left = leftInset.toPx()
        detectTapGestures(onDoubleTap = { p ->
            zoom.window = if (zoom.window.isFull) ZoomWindow.FULL.zoom(4.0, ((p.x - left) / (size.width - left).coerceAtLeast(1f)).toDouble(), minWidth)
            else ZoomWindow.FULL
        })
    }

/** What's at each end of a graph, and the way back to the full view between them. Always the same height. */
@Composable
internal fun ZoomAxis(zoom: ChartZoom, start: String, end: String) {
    Row(Modifier.fillMaxWidth().height(36.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(start, color = Palette.muted, fontSize = 12.sp, modifier = Modifier.weight(1f).testTag("from"))
        if (zoom.window.isFull) {
            Text("Pinch to zoom", color = Palette.muted.copy(alpha = 0.7f), fontSize = 11.sp)
        } else {
            Text(
                "Full view", color = Palette.accent, fontSize = 13.sp,
                modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(Palette.panelHi)
                    .clickable { zoom.window = ZoomWindow.FULL }.padding(horizontal = 16.dp, vertical = 7.dp),
            )
        }
        Text(end, color = Palette.muted, fontSize = 12.sp, textAlign = TextAlign.End, modifier = Modifier.weight(1f).testTag("to"))
    }
}

/** What a day's graph shows. */
internal enum class DayValue { ALTITUDE, SPEED;
    fun of(p: TrackPoint): Double = if (this == ALTITUDE) p.altM else p.speedMps
}

/** The stretch of a day on screen, ready to draw: detail comes from the full track, however close you zoom. */
internal class DayView(val from: Double, val to: Double, val base: List<TrackPoint>, val parts: List<Pair<Color, List<TrackPoint>>>, val lo: Double, val hi: Double)

private const val DAY_POINTS = 1200
/** Closest zoom on a day's graph. */
private const val MIN_DAY_MS = 20_000.0

@Composable
internal fun rememberDayView(s: SessionSummary, spans: List<Span>, zoom: ChartZoom, value: DayValue): DayView {
    val w = zoom.window
    return remember(s, spans, w, value) {
        val (a, b) = w.range(s.track.first().tMs.toDouble(), s.track.last().tMs.toDouble())
        val base = Insights.window(s.track, a, b, DAY_POINTS, { it.tMs.toDouble() }, { value.of(it) })
        val parts = spans.filter { it.endMs >= a && it.startMs <= b }.map { sp ->
            val x0 = maxOf(a, sp.startMs.toDouble()); val x1 = minOf(b, sp.endMs.toDouble())
            val n = ((x1 - x0) / (b - a).coerceAtLeast(1.0) * DAY_POINTS).toInt().coerceAtLeast(12)
            activityColor(sp.activity) to Insights.window(s.track, x0, x1, n, { it.tMs.toDouble() }, { value.of(it) })
        }
        val seen = base.filter { it.tMs >= a && it.tMs <= b }.ifEmpty { base }
        DayView(a, b, base, parts, seen.minOf { value.of(it) }, seen.maxOf { value.of(it) })
    }
}

/** One value over the day, coloured by what you were doing. The height always fits what's on screen. */
@Composable
internal fun DayLine(
    s: SessionSummary, v: DayView, zoom: ChartZoom, tag: String, height: Dp,
    yMin: Double? = null, minSpan: Double, value: DayValue, yLabel: ((Double) -> String)? = null,
) {
    val left = if (yLabel != null) 36.dp else 0.dp
    val total = (s.track.last().tMs - s.track.first().tMs).coerceAtLeast(1)
    val lo = yMin ?: v.lo
    val span = (v.hi - lo).coerceAtLeast(minSpan)
    Canvas(Modifier.fillMaxWidth().height(height).testTag(tag).chartGestures(zoom, left, MIN_DAY_MS / total)) {
        val x0 = left.toPx()
        val pad = 2.dp.toPx()
        fun x(t: Long) = x0 + ((t - v.from) / (v.to - v.from).coerceAtLeast(1.0) * (size.width - x0)).toFloat()
        fun y(a: Double) = pad + ((size.height - 2 * pad) * (1 - (a - lo) / span)).toFloat()
        if (yLabel != null) gridLines(x0, lo, lo + span, ::y, yLabel)
        else drawLine(Palette.other.copy(alpha = 0.4f), Offset(0f, size.height), Offset(size.width, size.height))
        fun line(seg: List<TrackPoint>, color: Color, width: Stroke) {
            if (seg.size < 2) return
            drawPath(Path().apply {
                moveTo(x(seg[0].tMs), y(value.of(seg[0])))
                for (i in 1 until seg.size) lineTo(x(seg[i].tMs), y(value.of(seg[i])))
            }, color, style = width)
        }
        clipRect(left = x0) {
            line(v.base, Palette.other, Stroke(width = 1.dp.toPx()))
            // Each part only inside its own time: its line runs one point past both ends.
            for ((color, seg) in v.parts) line(seg, color, Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

private val clockS = SimpleDateFormat("h:mm:ss a", Locale.getDefault())

/** Clock times at the ends of what's on screen, with seconds when that's under ten minutes. */
@Composable
internal fun DayAxis(v: DayView, zoom: ChartZoom) {
    fun f(t: Double) = if (v.to - v.from < 600_000) clockS.format(Date(t.toLong())) else SessionStore.clock(t.toLong())
    ZoomAxis(zoom, f(v.from), f(v.to))
}
