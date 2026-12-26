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
    val length = profile.first.lastOrNull()?.x ?: 0.0
    val zoom = rememberChartZoom("$id/${leg.startMs}")

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("← Day") }
                trail?.primary?.detail?.let { Text("● ", color = difficultyColor(it)) }
                Text("Run ${run.no}" + (trail?.label?.let { " · $it" } ?: ""), fontWeight = FontWeight.SemiBold)
            }
            Text("${dayClock(leg.startMs)} – ${dayClock(leg.endMs)}", color = Palette.muted, fontSize = 13.sp)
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
                ) + if (s.hasMotion) listOf("Wipeouts" to "${s.wipeoutsIn(leg).size}") + motionTiles(turns, units) else emptyList(),
            )
        }
        item {
            ChartCard("Profile", "${units.alt(leg.startAltM)} → ${units.alt(leg.endAltM)}") {
                LineChart(profile.first, Palette.run, zoom, length, "profile", minSpan = 10.0, yLabel = { units.altNumber(it) })
                DistanceAxis(length, zoom, units)
            }
        }
        item {
            ChartCard("Speed down the run", units.speedUnit) {
                LineChart(profile.second, Palette.warn, zoom, length, "run speed", yMin = 0.0, minSpan = 2.0, yLabel = { units.speedShort(it) })
                DistanceAxis(length, zoom, units)
            }
        }
        if (s.hasMotion) {
            item { ForceChart(s, leg, zoom, length, units) }
            item { TurnStrip(leg, turns) }
        }
        item { TrackMap(s, id, highlight = leg) }
        item { MakeSegment(s, leg, trail?.label ?: "Run ${run.no} section", units) }
    }
}

/** Distance from the top at both ends of what's on screen. */
@Composable
internal fun DistanceAxis(length: Double, zoom: ChartZoom, units: Units) {
    val (a, b) = zoom.window.range(0.0, length)
    // Tenths of a mile say nothing up close.
    fun f(m: Double) = if (zoom.window.isFull || b - a > 2000) units.dist(m) else units.alt(m)
    ZoomAxis(zoom, if (a < 1) "top" else f(a), f(b))
}
