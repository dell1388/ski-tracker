package dev.skitracker

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.Activity
import dev.skitracker.core.Insights
import dev.skitracker.core.Span
import dev.skitracker.core.Timeline
import dev.skitracker.core.LegType
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.TrackPoint
import kotlin.math.roundToInt

internal fun activityColor(a: Activity): Color = when (a) {
    Activity.SKIING -> Palette.run
    Activity.LIFT -> Palette.lift
    Activity.LIFT_LINE -> Palette.wait
    Activity.CLIMB -> Palette.climb
    Activity.WALKING -> Palette.walk
    Activity.STANDING -> Palette.stand
    Activity.BREAK -> Palette.rest
}

/** Track points inside [sp], thinned (peaks kept), with one neighbour each side so lines meet. */
internal fun spanTrack(s: SessionSummary, sp: Span, maxPoints: Int = 200): List<TrackPoint> {
    val tr = s.track
    var a = tr.binarySearchBy(sp.startMs) { it.tMs }.let { if (it < 0) -it - 1 else it }
    var b = tr.binarySearchBy(sp.endMs) { it.tMs }.let { if (it < 0) -it - 2 else it }
    a = (a - 1).coerceAtLeast(0); b = (b + 1).coerceAtMost(tr.size - 1)
    if (b <= a) return emptyList()
    return Insights.thin(tr.subList(a, b + 1), maxPoints) { it.altM }
}

/** Colour key for the activities that appear. */
@Composable
internal fun ActivityKey(present: Collection<Activity>) {
    val list = Activity.entries.filter { it in present }
    list.chunked(4).forEach { row ->
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            row.forEach { a ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(activityColor(a)))
                    Text(" ${a.label}", fontSize = 11.sp, color = Palette.muted)
                }
            }
        }
    }
}

/** Altitude over the day, coloured by what you were doing. */
@Composable
fun AltitudeProfile(s: SessionSummary, units: Units, modifier: Modifier = Modifier) {
    val pts = remember(s) { Insights.thin(s.track, 500) { it.altM } }
    val spans = remember(s) { Timeline.of(s) }
    val spanPts = remember(spans) { spans.map { it to spanTrack(s, it) } }
    if (pts.size < 2) return
    val t0 = pts.first().tMs
    val t1 = pts.last().tMs
    val lo = pts.minOf { it.altM }
    val hi = pts.maxOf { it.altM }
    val span = (hi - lo).coerceAtLeast(20.0)

    Card(modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row {
                Text("Altitude", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text("${units.alt(lo)} – ${units.alt(hi)}", color = Palette.muted, fontSize = 13.sp)
            }
            Canvas(Modifier.fillMaxWidth().height(120.dp).padding(top = 8.dp)) {
                fun x(t: Long) = ((t - t0).toFloat() / (t1 - t0).coerceAtLeast(1)) * size.width
                fun y(a: Double) = (size.height * (1 - (a - lo) / span)).toFloat()
                val stroke = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)

                fun line(seg: List<TrackPoint>, color: Color, width: Stroke) {
                    if (seg.size < 2) return
                    val p = Path().apply {
                        moveTo(x(seg[0].tMs), y(seg[0].altM))
                        for (q in seg.drop(1)) lineTo(x(q.tMs), y(q.altM))
                    }
                    drawPath(p, color, style = width)
                }
                line(pts, Palette.other, Stroke(width = 1.5.dp.toPx()))
                for ((sp, seg) in spanPts) line(seg, activityColor(sp.activity), stroke)
                drawLine(Palette.other.copy(alpha = 0.4f), Offset(0f, size.height), Offset(size.width, size.height))
            }
            Row(Modifier.padding(top = 6.dp)) {
                Text(SessionStore.clock(t0), color = Palette.muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Text(SessionStore.clock(t1), color = Palette.muted, fontSize = 12.sp)
            }
            ActivityKey(spans.map { it.activity }.toSet())
        }
    }
}

/** Where the day went, by activity, as one stacked bar with a legend. */
@Composable
fun TimeSplit(totals: Map<Activity, Double>) {
    val total = totals.values.sum()
    val skiing = totals[Activity.SKIING] ?: 0.0
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Skiing ${if (total > 0) (skiing / total * 100).roundToInt() else 0}% of the day", fontWeight = FontWeight.SemiBold)
            if (total > 0) {
                Row(Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp))) {
                    for (a in Activity.entries) {
                        val v = totals[a] ?: 0.0
                        if (v > 0) Box(Modifier.weight(v.toFloat()).height(14.dp).background(activityColor(a)))
                    }
                }
            }
            Activity.entries.filter { (totals[it] ?: 0.0) > 0 }.chunked(2).forEach { row ->
                Row {
                    row.forEach { a -> Box(Modifier.weight(1f)) { Legend(activityColor(a), a.label, totals[a] ?: 0.0) } }
                    if (row.size == 1) Box(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun Legend(c: Color, label: String, s: Double) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(RoundedCornerShape(5.dp)).background(c))
        Text("  $label ${Units.duration(s)}", fontSize = 13.sp, color = Palette.muted)
    }
}
