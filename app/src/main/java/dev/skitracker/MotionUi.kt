package dev.skitracker

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.Fatigue
import dev.skitracker.core.Insights
import dev.skitracker.core.Leg
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.Turn
import dev.skitracker.core.TurnStats
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal fun gText(g: Double): String = if (g > 0) "%.1f g".format(g) else "–"
internal fun rhythmText(r: Double): String = if (r.isNaN()) "–" else "${(r * 100).roundToInt()}%"

private const val ESTIMATE = "Estimates from the phone in your pocket. Not yet checked against real snow."

/** Turn and force tiles for a run or a day. */
internal fun motionTiles(st: TurnStats, units: Units): List<Pair<String, String>> = buildList {
    if (st.count > 0) {
        add("Turns" to "${st.count}")
        add("Avg turn" to "%.1f s".format(st.avgDurationS))
        add("Turn radius" to units.alt(st.avgRadiusM))
        add("Rhythm" to rhythmText(st.rhythm))
        add("Avg turn force" to gText(st.avgTurnG))
        add("Strongest turn" to gText(st.strongestG))
    }
    if (st.hardestKnockG > 0) add("Hardest bump" to gText(st.hardestKnockG))
}

/** The day's turns and g-force: totals, and left against right. */
@Composable
internal fun TurnsCard(s: SessionSummary, units: Units) {
    if (!s.hasMotion) return
    val st = remember(s) { TurnStats.ofDay(s) }
    ChartCard("Turns and g-force", "estimates") {
        if (st.count == 0) {
            Text("No turns found. They need a gyroscope, and a run on a slope.", color = Palette.muted, fontSize = 13.sp)
        }
        motionTiles(st, units).chunked(3).forEach { row ->
            Row {
                row.forEach { (label, value) ->
                    Column(Modifier.weight(1f)) {
                        Text(label, color = Palette.muted, fontSize = 12.sp)
                        Text(value, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        if (st.left.size >= 5 && st.right.size >= 5) LeftRight(st)
        Text("Rhythm: how alike each turn's length is to the one before. Turn force: 1 g is standing still.", color = Palette.muted, fontSize = 12.sp)
        Text(ESTIMATE, color = Palette.muted, fontSize = 12.sp)
    }
}

@Composable
internal fun LeftRight(st: TurnStats) {
    fun side(name: String, t: List<Turn>): String {
        val clean = t.filter { !it.landing }
        val g = if (clean.isEmpty()) 0.0 else clean.sumOf { it.peakG } / clean.size
        return "$name ${t.size} · ${"%.1f".format(t.sumOf { it.durationS } / t.size)} s · ${"%.2f".format(g)} g"
    }
    Row {
        Text(side("Left", st.left), color = Palette.run, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(side("Right", st.right), color = Palette.warn, fontSize = 13.sp)
    }
}

/** Every turn of a run in order: left above the line, right below, width = time, height = force. */
@Composable
internal fun TurnStrip(leg: Leg, st: TurnStats) {
    if (st.count < 2) return
    ChartCard("Turn by turn", "taller = more force") {
        val top = max(st.turns.maxOf { it.peakG }, 1.5)
        Canvas(Modifier.fillMaxWidth().height(110.dp)) {
            val mid = size.height / 2
            val span = (leg.endMs - leg.startMs).coerceAtLeast(1).toFloat()
            for (t in st.turns) {
                val x0 = (t.startMs - leg.startMs) / span * size.width
                val x1 = (t.endMs - leg.startMs) / span * size.width
                val h = (((t.peakG - 0.9) / (top - 0.9)).coerceIn(0.05, 1.0) * (mid - 2)).toFloat()
                drawRoundRect(
                    if (t.left) Palette.run else Palette.warn,
                    topLeft = Offset(x0, if (t.left) mid - h else mid),
                    size = Size((x1 - x0 - 1f).coerceAtLeast(1f), h),
                    cornerRadius = CornerRadius(1.5.dp.toPx()),
                )
            }
            drawLine(Palette.other, Offset(0f, mid), Offset(size.width, mid))
        }
        if (st.left.isNotEmpty() && st.right.isNotEmpty()) LeftRight(st)
    }
}

/** G-force against distance down one run. */
@Composable
internal fun ForceChart(s: SessionSummary, leg: Leg, zoom: ChartZoom, length: Double, units: Units) {
    val pts = remember(s, leg) { Insights.forceProfile(s, leg) }
    if (pts.size < 5) return
    ChartCard("G-force down the run", "estimate, smoothed") {
        LineChart(pts, Palette.good, zoom, length, "g-force", yMin = 0.5, minSpan = 0.5, yLabel = { "%.1f".format(it) })
        DistanceAxis(length, zoom, units)
    }
}

/** Late runs against early runs, adjusted for steepness. A performance trend, not a health reading. */
@Composable
internal fun FatigueCard(s: SessionSummary) {
    if (s.turns.isEmpty()) return
    val f = remember(s) { Fatigue.of(s) }
    var metric by remember { mutableStateOf(Fatigue.Metric.SPEED) }
    ChartCard("Fatigue trend", "estimate") {
        if (f.verdict == Fatigue.Verdict.TOO_FEW) {
            Text("Needs ${Fatigue.MIN_RUNS} runs with at least ${Fatigue.MIN_TURNS} turns each.", color = Palette.muted, fontSize = 13.sp)
            return@ChartCard
        }
        val (head, color) = when (f.verdict) {
            Fatigue.Verdict.FADING -> "Fading by the end" to Palette.warn
            Fatigue.Verdict.BUILDING -> "Stronger by the end" to Palette.good
            else -> "Held steady" to Palette.accent
        }
        Text(head, color = color, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Text(
            "Last runs against first: " + f.changes.joinToString(" · ") { c ->
                "${c.metric.label.lowercase()} " + if (!c.clear) "about the same" else "${if (c.percent > 0) "+" else "−"}${abs(c.percent).roundToInt()}%"
            },
            fontSize = 14.sp,
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(Fatigue.Metric.entries.toList()) { m ->
                FilterChip(selected = metric == m, onClick = { metric = m }, label = { Text(m.label, fontSize = 12.sp) })
            }
        }
        val rows = f.runs.filter { !(it.percent[metric] ?: Double.NaN).isNaN() }
        BarChart(rows.map { it.percent[metric]!!.coerceAtLeast(0.0) }, rows.map { "${it.no}" }, barColor(metric), { "${it.roundToInt()}" })
        Text(
            "Each run as % of your first runs, evened out for steepness. It tracks how you skied, not your body: snow, crowds and taking it easy move it too.",
            color = Palette.muted, fontSize = 12.sp,
        )
    }
}

private fun barColor(m: Fatigue.Metric): Color = when (m) {
    Fatigue.Metric.SPEED -> Palette.warn
    Fatigue.Metric.FORCE -> Palette.good
    Fatigue.Metric.RHYTHM -> Palette.run
}
