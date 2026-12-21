package dev.skitracker

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.ChartPoint
import dev.skitracker.core.Insights
import dev.skitracker.core.Leg
import dev.skitracker.core.LegType
import dev.skitracker.core.RunInsight
import dev.skitracker.core.SessionSummary
import kotlin.math.max
import kotlin.math.roundToInt

// ---- building blocks ---------------------------------------------------------------------

@Composable
fun ChartCard(title: String, subtitle: String? = null, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row {
                Text(title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                subtitle?.let { Text(it, color = Palette.muted, fontSize = 13.sp) }
            }
            content()
        }
    }
}

private fun DrawScope.label(text: String, x: Float, y: Float, color: Color = Palette.muted, sizeSp: Float = 11f, bold: Boolean = false, center: Boolean = true) {
    val p = Paint().apply {
        isAntiAlias = true
        this.color = color.toArgb()
        textSize = sizeSp * density * fontScale
        textAlign = if (center) Paint.Align.CENTER else Paint.Align.LEFT
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    drawContext.canvas.nativeCanvas.drawText(text, x, y, p)
}

/** Simple bar chart with labels under the bars and values on top. */
@Composable
fun BarChart(
    values: List<Double>,
    labels: List<String>,
    color: Color,
    valueText: (Double) -> String,
    highlight: Int = -1,
    height: Int = 150,
) {
    if (values.isEmpty()) return
    val top = max(values.max(), 1e-9)
    Canvas(Modifier.fillMaxWidth().height(height.dp)) {
        val n = values.size
        val gap = 4.dp.toPx()
        val labelH = 16.dp.toPx()
        val valueH = 14.dp.toPx()
        val w = (size.width - gap * (n - 1)) / n
        val chartH = size.height - labelH - valueH
        val every = maxOf(1, (n + 11) / 12)
        values.forEachIndexed { i, v ->
            val h = (v / top * chartH).toFloat()
            val x = i * (w + gap)
            drawRoundRect(
                if (i == highlight) Palette.warn else color,
                topLeft = Offset(x, valueH + chartH - h),
                size = Size(w, h.coerceAtLeast(1f)),
                cornerRadius = CornerRadius(3.dp.toPx()),
            )
            if (i % every == 0 || i == highlight) {
                label(labels[i], x + w / 2, size.height - 3.dp.toPx())
                if (n <= 16 || i == highlight) label(valueText(v), x + w / 2, valueH + chartH - h - 3.dp.toPx(), sizeSp = 10f)
            }
        }
    }
}

/** Line chart; [segments] optionally recolours x-ranges (e.g. runs vs lifts). */
@Composable
fun LineChart(
    points: List<ChartPoint>,
    color: Color,
    height: Int = 130,
    yMin: Double? = null,
    segments: List<Triple<Double, Double, Color>> = emptyList(),
    yLabel: (Double) -> String,
) {
    if (points.size < 2) return
    val x0 = points.first().x
    val x1 = points.last().x
    val lo = yMin ?: points.minOf { it.y }
    val hi = max(points.maxOf { it.y }, lo + 1e-6)
    Canvas(Modifier.fillMaxWidth().height(height.dp)) {
        val left = 36.dp.toPx()
        val w = size.width - left
        fun x(v: Double) = left + ((v - x0) / (x1 - x0).coerceAtLeast(1e-9) * w).toFloat()
        fun y(v: Double) = (size.height * (1 - (v - lo) / (hi - lo))).toFloat()
        for (f in listOf(0.0, 0.5, 1.0)) {
            val v = lo + (hi - lo) * f
            val yy = y(v).coerceIn(10f, size.height - 2f)
            drawLine(Palette.other.copy(alpha = 0.3f), Offset(left, y(v)), Offset(size.width, y(v)))
            label(yLabel(v), 0f, yy, center = false, sizeSp = 10f)
        }
        val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun path(pts: List<ChartPoint>) = Path().apply {
            moveTo(x(pts[0].x), y(pts[0].y))
            for (p in pts.drop(1)) lineTo(x(p.x), y(p.y))
        }
        if (segments.isEmpty()) {
            drawPath(path(points), color, style = stroke)
        } else {
            drawPath(path(points), Palette.other, style = Stroke(width = 1.dp.toPx()))
            for ((a, b, c) in segments) {
                // Include the neighbouring point on each side so a thinned series still reaches the edges.
                val first = points.indexOfFirst { it.x >= a }
                val last = points.indexOfLast { it.x <= b }
                if (first < 0 || last < first) continue
                val seg = points.subList(maxOf(0, first - 1), minOf(points.size, last + 2))
                if (seg.size >= 2) drawPath(path(seg), c, style = stroke)
            }
        }
    }
}

// ---- day charts --------------------------------------------------------------------------

/** The day's track as a map (no tiles): runs blue and numbered, lifts amber dashed. */
@Composable
fun TrackMap(s: SessionSummary, highlight: Leg? = null) {
    val pts = remember(s) {
        val step = maxOf(1, s.track.size / 1500)
        val sub = s.track.filterIndexed { i, _ -> i % step == 0 }
        sub.zip(Insights.projected(sub))
    }
    if (pts.size < 2) return
    val runs = remember(s) { s.legs.filter { it.type == LegType.RUN } }
    ChartCard("Map", "${runs.size} runs") {
        Canvas(Modifier.fillMaxWidth().aspectRatio(1.1f)) {
            val xs = pts.map { it.second.x }
            val ys = pts.map { it.second.y }
            val minX = xs.min(); val maxX = xs.max(); val minY = ys.min(); val maxY = ys.max()
            val pad = 14.dp.toPx()
            val scale = minOf((size.width - 2 * pad) / (maxX - minX).coerceAtLeast(1.0), (size.height - 2 * pad) / (maxY - minY).coerceAtLeast(1.0)).toFloat()
            val ox = (size.width - (maxX - minX).toFloat() * scale) / 2
            val oy = (size.height - (maxY - minY).toFloat() * scale) / 2
            fun o(p: ChartPoint) = Offset(ox + ((p.x - minX) * scale).toFloat(), size.height - oy - ((p.y - minY) * scale).toFloat())

            fun draw(from: Long, to: Long, color: Color, width: Float, dashed: Boolean = false) {
                val first = pts.indexOfFirst { it.first.tMs >= from }
                val last = pts.indexOfLast { it.first.tMs <= to }
                if (first < 0 || last < first) return
                val seg = pts.subList(maxOf(0, first - 1), minOf(pts.size, last + 2))
                if (seg.size < 2) return
                val p = Path().apply {
                    moveTo(o(seg[0].second).x, o(seg[0].second).y)
                    for (q in seg.drop(1)) o(q.second).let { lineTo(it.x, it.y) }
                }
                drawPath(p, color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round,
                    pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(10f, 8f)) else null))
            }
            draw(pts.first().first.tMs, pts.last().first.tMs, Palette.other.copy(alpha = 0.6f), 1.dp.toPx())
            for (leg in s.legs) {
                val dim = highlight != null && leg != highlight
                when (leg.type) {
                    LegType.RUN -> draw(leg.startMs, leg.endMs, if (dim) Palette.run.copy(alpha = 0.25f) else Palette.run, 2.5.dp.toPx())
                    else -> draw(leg.startMs, leg.endMs, if (dim) Palette.lift.copy(alpha = 0.25f) else Palette.lift, 2.dp.toPx(), dashed = true)
                }
            }
            if (highlight == null) {
                runs.forEachIndexed { i, leg ->
                    pts.firstOrNull { it.first.tMs >= leg.startMs }?.let {
                        val c = o(it.second)
                        drawCircle(Palette.bg, 8.dp.toPx(), c)
                        label("${i + 1}", c.x, c.y + 4.dp.toPx(), Color.White, 10f, bold = true)
                    }
                }
            }
        }
    }
}

@Composable
fun SpeedOverDay(s: SessionSummary, units: Units) {
    val pts = remember(s) { Insights.speedSeries(s) }
    val segs = remember(s) {
        s.legs.map { Triple(it.startMs.toDouble(), it.endMs.toDouble(), if (it.type == LegType.RUN) Palette.run else Palette.lift) }
    }
    ChartCard("Speed", "top ${units.speed(s.topSpeedMps)}") {
        LineChart(pts, Palette.run, yMin = 0.0, segments = segs, yLabel = { units.speedShort(it) })
        Row {
            Text(SessionStore.clock(s.startMs), color = Palette.muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
            Text(SessionStore.clock(s.endMs), color = Palette.muted, fontSize = 12.sp)
        }
    }
}

private enum class RunMetric(val label: String) { VERTICAL("Vertical"), TOP("Top speed"), AVG("Avg speed"), PITCH("Steepest"), TIME("Time") }

/** Every run side by side, by a metric you pick. */
@Composable
fun RunComparison(runs: List<RunInsight>, units: Units) {
    if (runs.isEmpty()) return
    var metric by remember { mutableStateOf(RunMetric.VERTICAL) }
    val values = runs.map {
        when (metric) {
            RunMetric.VERTICAL -> it.leg.verticalM
            RunMetric.TOP -> it.leg.maxSpeedMps
            RunMetric.AVG -> it.leg.avgSpeedMps
            RunMetric.PITCH -> it.steepestPitchDeg
            RunMetric.TIME -> it.leg.durationS
        }
    }
    val fmt: (Double) -> String = when (metric) {
        RunMetric.VERTICAL -> { v -> units.altShort(v) }
        RunMetric.TOP, RunMetric.AVG -> { v -> units.speedShort(v) }
        RunMetric.PITCH -> { v -> "${v.roundToInt()}°" }
        RunMetric.TIME -> { v -> "${(v / 60).roundToInt()}m" }
    }
    val best = if (metric == RunMetric.TIME) values.indexOf(values.min()) else values.indexOf(values.max())
    ChartCard("Runs compared", "best: run ${best + 1}") {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(RunMetric.entries.toList()) { m ->
                FilterChip(selected = metric == m, onClick = { metric = m }, label = { Text(m.label, fontSize = 12.sp) })
            }
        }
        BarChart(values, runs.map { "${it.no}" }, Palette.run, fmt, highlight = best)
    }
}

/** Minutes spent at each speed while skiing. */
@Composable
fun SpeedSpread(s: SessionSummary, units: Units) {
    val hist = remember(s) { Insights.speedHistogram(s, binMps = 2.5, maxMps = 27.5).dropLastWhile { it.y < 1 } }
    if (hist.isEmpty()) return
    ChartCard("Time at speed", "minutes while skiing") {
        BarChart(hist.map { it.y / 60 }, hist.map { units.speedShort(it.x) }, Palette.run, { "${it.roundToInt()}" })
    }
}

@Composable
fun VerticalByHour(s: SessionSummary, units: Units) {
    val bars = remember(s) { Insights.verticalByHour(s) }
    if (bars.isEmpty()) return
    ChartCard("Vertical by hour") {
        BarChart(bars.map { it.y }, bars.map { hourLabel(it.x.toInt()) }, Palette.good, { units.altShort(it) })
    }
}

@Composable
fun Highlights(lines: List<String>) {
    if (lines.isEmpty()) return
    ChartCard("Highlights") {
        lines.forEach { Text("• $it", fontSize = 14.sp) }
    }
}

fun hourLabel(h: Int): String = when {
    h == 0 -> "12a"; h < 12 -> "${h}a"; h == 12 -> "12p"; else -> "${h - 12}p"
}
