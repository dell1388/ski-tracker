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
import dev.skitracker.core.Insights
import dev.skitracker.core.LegType
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.TrackPoint
import kotlin.math.roundToInt

/** Altitude over the day: runs in blue, lifts in amber, everything else grey. */
@Composable
fun AltitudeProfile(s: SessionSummary, units: Units, modifier: Modifier = Modifier) {
    val pts = remember(s) { Insights.thin(s.track, 500) { it.altM } }
    val legPts = remember(s) { s.legs.map { it to Insights.legTrack(s, it) } }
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
                for ((leg, seg) in legPts) {
                    line(seg, if (leg.type == LegType.RUN) Palette.run else Palette.lift, stroke)
                }
                drawLine(Palette.other.copy(alpha = 0.4f), Offset(0f, size.height), Offset(size.width, size.height))
            }
            Row(Modifier.padding(top = 6.dp)) {
                Text(SessionStore.clock(t0), color = Palette.muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Text(SessionStore.clock(t1), color = Palette.muted, fontSize = 12.sp)
            }
        }
    }
}

/** Where the day went, as one stacked bar with a legend. */
@Composable
fun TimeSplit(runS: Double, liftS: Double, waitS: Double, otherS: Double, skiingFraction: Double) {
    val total = runS + liftS + waitS + otherS
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Skiing ${(skiingFraction * 100).roundToInt()}% of the day", fontWeight = FontWeight.SemiBold)
            if (total > 0) {
                Row(Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp))) {
                    listOf(runS to Palette.run, liftS to Palette.lift, waitS to Palette.wait, otherS to Palette.other).forEach { (v, c) ->
                        if (v > 0) Box(Modifier.weight(v.toFloat()).height(14.dp).background(c))
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Legend(Palette.run, "Skiing", runS)
                Legend(Palette.lift, "Lifts", liftS)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Legend(Palette.wait, "In line", waitS)
                Legend(Palette.other, "Other", otherS)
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
