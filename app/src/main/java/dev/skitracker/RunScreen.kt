package dev.skitracker

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.ChartPoint
import dev.skitracker.core.Insights
import dev.skitracker.core.LegTrails
import dev.skitracker.core.RunInsight
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.TurnStats
import kotlin.math.roundToInt

/** One run in detail: numbers, profile down the run, speed down the run, where it was. */
@Composable
internal fun RunScreen(id: String, s: SessionSummary, run: RunInsight, trail: LegTrails?, units: Units, onBack: () -> Unit) {
    val leg = run.leg
    val profile = remember(s, leg) { Insights.runProfile(s, leg) }
    val turns = remember(s, leg) { TurnStats.of(s, leg) }
    val distFmt: (Double) -> String = { if (units.imperial) "%.1f mi".format(it / 1609.344) else "%.1f km".format(it / 1000) }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("← Day") }
                trail?.primary?.detail?.let { Text("● ", color = difficultyColor(it)) }
                Text("Run ${run.no}" + (trail?.label?.let { " · $it" } ?: ""), fontWeight = FontWeight.SemiBold)
            }
            Text("${SessionStore.clock(leg.startMs)} – ${SessionStore.clock(leg.endMs)}", color = Palette.muted, fontSize = 13.sp)
        }
        item {
            StatGrid(
                listOf(
                    "Vertical" to units.alt(leg.verticalM),
                    "Distance" to units.dist(leg.distanceM),
                    "Time" to Units.duration(leg.durationS),
                    "Top speed" to units.speed(leg.maxSpeedMps),
                    "Avg speed" to units.speed(leg.avgSpeedMps),
                    "Avg pitch" to "${run.avgPitchDeg.roundToInt()}°",
                    "Steepest" to "${run.steepestPitchDeg.roundToInt()}°",
                    "Vert / min" to units.alt(run.verticalPerMin),
                    "Jumps" to "${leg.jumps.size}",
                    "Best air" to (leg.jumps.maxOfOrNull { it.airtimeS }?.let { "%.2f s".format(it) } ?: "–"),
                ) + if (s.hasMotion) motionTiles(turns, units) else emptyList(),
            )
        }
        item {
            ChartCard("Profile", "${units.alt(leg.startAltM)} → ${units.alt(leg.endAltM)}") {
                LineChart(profile.first, Palette.run, yLabel = { units.altShort(it) })
                DistanceAxis(profile.first, distFmt)
            }
        }
        item {
            ChartCard("Speed down the run", units.speedUnit) {
                LineChart(profile.second, Palette.warn, yMin = 0.0, yLabel = { units.speedShort(it) })
                DistanceAxis(profile.second, distFmt)
            }
        }
        if (s.hasMotion) {
            item { ForceChart(s, leg, distFmt) }
            item { TurnStrip(leg, turns) }
        }
        item { TrackMap(s, id, highlight = leg) }
        item { MakeSegment(s, leg, trail?.label ?: "Run ${run.no} section", units) }
    }
}

@Composable
internal fun DistanceAxis(pts: List<ChartPoint>, fmt: (Double) -> String) {
    if (pts.isEmpty()) return
    Row {
        Text("top", color = Palette.muted, fontSize = 12.sp, modifier = androidx.compose.ui.Modifier.weight(1f))
        Text(fmt(pts.last().x), color = Palette.muted, fontSize = 12.sp)
    }
}
