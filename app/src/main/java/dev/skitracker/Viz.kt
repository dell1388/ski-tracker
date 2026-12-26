package dev.skitracker

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.ChartPoint
import dev.skitracker.core.Insights
import dev.skitracker.core.RunInsight
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.TurnStats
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

/** Three faint lines with their values, for a graph whose plot starts at [left]. */
internal fun DrawScope.gridLines(left: Float, lo: Double, hi: Double, y: (Double) -> Float, text: (Double) -> String) {
    for (f in listOf(0.0, 0.5, 1.0)) {
        val v = lo + (hi - lo) * f
        drawLine(Palette.other.copy(alpha = 0.3f), Offset(left, y(v)), Offset(size.width, y(v)))
        label(text(v), 0f, (y(v) + 3.5.dp.toPx()).coerceIn(9.dp.toPx(), size.height - 1.dp.toPx()), center = false, sizeSp = 10f)
    }
}

/**
 * Line chart down a run, x = metres from the top out of [length]. Zooms with [zoom]; the height
 * always fits what's on screen, but never less than [minSpan] so a flat bit doesn't look wild.
 */
@Composable
internal fun LineChart(
    points: List<ChartPoint>,
    color: Color,
    zoom: ChartZoom,
    length: Double,
    tag: String,
    height: Int = 130,
    yMin: Double? = null,
    minSpan: Double,
    yLabel: (Double) -> String,
) {
    if (points.size < 2 || length <= 0) return
    val w = zoom.window
    val seen = remember(points, w, length) {
        val (a, b) = w.range(0.0, length)
        Insights.window(points, a, b, 800, { it.x }, { it.y })
    }
    val (from, to) = w.range(0.0, length)
    val lo = yMin ?: seen.minOf { it.y }
    val hi = max(seen.maxOf { it.y }, lo + minSpan)
    Canvas(Modifier.fillMaxWidth().height(height.dp).testTag(tag).chartGestures(zoom, 36.dp, MIN_RUN_M / length)) {
        val left = 36.dp.toPx()
        val pad = 2.dp.toPx()
        fun x(v: Double) = left + ((v - from) / (to - from).coerceAtLeast(1e-9) * (size.width - left)).toFloat()
        fun y(v: Double) = pad + ((size.height - 2 * pad) * (1 - (v - lo) / (hi - lo))).toFloat()
        gridLines(left, lo, hi, ::y, yLabel)
        clipRect(left = left) {
            drawPath(Path().apply {
                moveTo(x(seen[0].x), y(seen[0].y))
                for (i in 1 until seen.size) lineTo(x(seen[i].x), y(seen[i].y))
            }, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

/** Closest zoom on a run's graph, metres across. */
private const val MIN_RUN_M = 50.0

// ---- day charts --------------------------------------------------------------------------

@Composable
internal fun SpeedOverDay(s: SessionSummary, units: Units, zoom: ChartZoom) {
    if (s.track.size < 2) return
    val spans = remember(s) { dev.skitracker.core.Timeline.of(s) }
    val v = rememberDayView(s, spans, zoom, DayValue.SPEED)
    ChartCard("Speed", "top ${units.speed(if (zoom.window.isFull) s.topSpeedMps else v.hi)}") {
        DayLine(s, v, zoom, "speed", 130.dp, yMin = 0.0, minSpan = 2.0, value = DayValue.SPEED, yLabel = { units.speedShort(it) })
        DayAxis(v, zoom)
        ActivityKey(spans.map { it.activity }.toSet())
    }
}

private enum class RunMetric(val label: String) { VERTICAL("Vertical"), TOP("Top speed"), AVG("Avg speed"), PITCH("Steepest"), TIME("Time"), TURNS("Turns"), FORCE("Turn force") }

/** Every run side by side, by a metric you pick. */
@Composable
fun RunComparison(s: SessionSummary, runs: List<RunInsight>, units: Units) {
    if (runs.isEmpty()) return
    var metric by remember { mutableStateOf(RunMetric.VERTICAL) }
    val stats = remember(s, runs) { runs.map { TurnStats.of(s, it.leg) } }
    val values = runs.map {
        when (metric) {
            RunMetric.VERTICAL -> it.leg.verticalM
            RunMetric.TOP -> it.leg.maxSpeedMps
            RunMetric.AVG -> it.leg.avgSpeedMps
            RunMetric.PITCH -> it.steepestPitchDeg
            RunMetric.TIME -> it.leg.durationS
            RunMetric.TURNS -> stats[it.no - 1].count.toDouble()
            RunMetric.FORCE -> stats[it.no - 1].avgTurnG
        }
    }
    val fmt: (Double) -> String = when (metric) {
        RunMetric.VERTICAL -> { v -> units.altShort(v) }
        RunMetric.TOP, RunMetric.AVG -> { v -> units.speedShort(v) }
        RunMetric.PITCH -> { v -> "${v.roundToInt()}°" }
        RunMetric.TIME -> { v -> "${(v / 60).roundToInt()}m" }
        RunMetric.TURNS -> { v -> "${v.roundToInt()}" }
        RunMetric.FORCE -> { v -> "%.1f".format(v) }
    }
    val best = if (metric == RunMetric.TIME) values.indexOf(values.min()) else values.indexOf(values.max())
    ChartCard("Runs compared", "best: run ${best + 1}") {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(RunMetric.entries.filter { s.turns.isNotEmpty() || (it != RunMetric.TURNS && it != RunMetric.FORCE) }) { m ->
                FilterChip(selected = metric == m, onClick = { metric = m }, label = { Text(m.label, fontSize = 12.sp) })
            }
        }
        BarChart(values, runs.map { "${it.no}" }, Palette.run, fmt, highlight = best)
    }
}

/** How long you skied at each speed, as a smooth curve: its height is the time per 1 mph or km/h. */
@Composable
fun SpeedSpread(s: SessionSummary, units: Units) {
    val curve = remember(s, units.imperial) {
        val one = units.speedValue(1.0)
        Insights.speedSpread(s).map { ChartPoint(units.speedValue(it.x), it.y / one) }
    }
    if (curve.isEmpty()) return
    val peak = curve.maxBy { it.y }
    val minutes = peak.y >= 60
    val top = roundUp(peak.y / if (minutes) 60 else 1)
    val fastest = curve.last().x
    ChartCard("Time at speed", "${if (minutes) "minutes" else "seconds"} at each ${units.speedUnit}") {
        Canvas(Modifier.fillMaxWidth().height(170.dp).testTag("time at speed")) {
            val left = 28.dp.toPx()
            val right = size.width - 8.dp.toPx()
            val above = 16.dp.toPx()
            val base = size.height - 18.dp.toPx()
            fun x(v: Double) = left + (v / fastest * (right - left)).toFloat()
            fun y(v: Double) = base - (v / top * (base - above)).toFloat()
            fun at(p: ChartPoint) = Offset(x(p.x), y(p.y / if (minutes) 60 else 1))

            for (v in listOf(0.0, top / 2, top)) {
                drawLine(Palette.other.copy(alpha = 0.3f), Offset(left, y(v)), Offset(right, y(v)))
                label(plain(v), 0f, y(v) + 3.5.dp.toPx(), center = false, sizeSp = 10f)
            }
            val every = if (fastest > 60) 10 else 5
            for (v in 0..fastest.toInt() step every) label("$v", x(v.toDouble()), size.height - 3.dp.toPx())

            val line = Path().apply {
                curve.forEachIndexed { i, p -> at(p).let { if (i == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) } }
            }
            val area = Path().apply {
                addPath(line)
                lineTo(x(fastest), base)
                lineTo(x(curve.first().x), base)
                close()
            }
            drawPath(area, Palette.run.copy(alpha = 0.25f))
            drawPath(line, Palette.run, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            val p = at(peak)
            drawCircle(Palette.warn, 3.5.dp.toPx(), p)
            val margin = 24.dp.toPx()
            label("${peak.x.roundToInt()} ${units.speedUnit}", p.x.coerceIn(left + margin, right - margin), p.y - 7.dp.toPx(), Palette.warn, bold = true)
        }
    }
}

/** The next round number up whose half is round too. */
private fun roundUp(v: Double): Double {
    var ten = 1e-3
    while (ten * 10 < v) ten *= 10
    return listOf(1, 2, 3, 4, 5, 6, 8, 10).first { it * ten >= v || it == 10 } * ten
}

/** 0.5, 1 or 12: no more decimals than needed. */
private fun plain(v: Double): String = String.format(java.util.Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')

@Composable
fun VerticalByHour(s: SessionSummary, units: Units) {
    val zone = LocalDayZone.current ?: java.time.ZoneId.systemDefault()
    val bars = remember(s, zone) { Insights.verticalByHour(s, zone) }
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

/** Minutes spent at each speed while skiing. */
@Composable
fun OldSpread(s: SessionSummary, units: Units) {
    val hist = remember(s) { Insights.speedHistogram(s, binMps = 2.5, maxMps = 27.5).dropLastWhile { it.y < 1 } }
    if (hist.isEmpty()) return
    ChartCard("OLD time at speed", "minutes while skiing") {
        BarChart(hist.map { it.y / 60 }, hist.map { units.speedShort(it.x) }, Palette.run, { "${it.roundToInt()}" })
    }
}

