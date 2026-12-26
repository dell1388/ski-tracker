package dev.skitracker

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.LegTrails
import dev.skitracker.core.LegType
import dev.skitracker.core.SessionSummary

/** "–" for days recorded without motion data, where nobody can tell. */
internal fun wipeoutCount(s: SessionSummary): String = if (s.hasMotion) "${s.wipeouts.size}" else "–"

/** Each of the day's wipeouts: which run, when, how fast and how hard. Tap for the run. */
@Composable
internal fun WipeoutsCard(s: SessionSummary, trails: List<LegTrails?>?, units: Units, onRun: (Int) -> Unit) {
    if (s.wipeouts.isEmpty()) return
    ChartCard("Wipeouts", "estimates") {
        var no = 0
        s.legs.forEachIndexed { i, leg ->
            if (leg.type != LegType.RUN) return@forEachIndexed
            val run = ++no
            for (w in s.wipeoutsIn(leg)) {
                Column(Modifier.fillMaxWidth().clickable { onRun(run) }.padding(vertical = 4.dp)) {
                    Text("${dayClock(w.tMs)} · Run $run" + (trails?.getOrNull(i)?.label?.let { " · $it" } ?: ""), fontWeight = FontWeight.SemiBold)
                    Text(
                        "Going ${units.speed(w.speedMps)} · hit ${gText(w.joltG)} · stopped ${Units.duration(w.stoppedS)}",
                        color = Palette.muted, fontSize = 13.sp,
                    )
                }
            }
        }
        Text(
            "A hard jolt while skiing, then no moving for 5 s or more. A soft fall can be missed. Not yet checked against real falls.",
            color = Palette.muted, fontSize = 12.sp,
        )
    }
}

/** The map's mark for a wipeout: a red cross. */
internal fun DrawScope.wipeoutMark(p: Offset) {
    val r = 5.dp.toPx()
    for ((width, color) in listOf(5.dp.toPx() to Palette.bg, 2.5.dp.toPx() to Palette.danger)) {
        drawLine(color, Offset(p.x - r, p.y - r), Offset(p.x + r, p.y + r), width, StrokeCap.Round)
        drawLine(color, Offset(p.x - r, p.y + r), Offset(p.x + r, p.y - r), width, StrokeCap.Round)
    }
}
