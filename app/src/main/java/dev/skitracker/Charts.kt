package dev.skitracker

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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.Activity
import dev.skitracker.core.Timeline
import dev.skitracker.core.SessionSummary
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
internal fun AltitudeProfile(s: SessionSummary, units: Units, zoom: ChartZoom) {
    if (s.track.size < 2) return
    val spans = remember(s) { Timeline.of(s) }
    val v = rememberDayView(s, spans, zoom, DayValue.ALTITUDE)
    ChartCard("Altitude", "${units.alt(v.lo)} – ${units.alt(v.hi)}") {
        DayLine(s, v, zoom, "altitude", 120.dp, minSpan = 20.0, value = DayValue.ALTITUDE)
        DayAxis(v, zoom)
        ActivityKey(spans.map { it.activity }.toSet())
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
