package dev.skitracker

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.Grade
import dev.skitracker.core.RunFilter
import dev.skitracker.core.RunItem
import dev.skitracker.core.RunSort
import dev.skitracker.core.TrailBest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** Sort, filter and view choices for a list of runs. */
@Stable
class RunListState {
    var sort by mutableStateOf(RunSort.TIME)
    var reversed by mutableStateOf(false)
    var filter by mutableStateOf(RunFilter())
    var table by mutableStateOf(false)
    var showLifts by mutableStateOf(true)

    /** Tap a sort: pick it, or flip its direction if it's already picked. */
    fun tapSort(s: RunSort) {
        if (sort == s) reversed = !reversed else { sort = s; reversed = false }
    }

    /** Lifts only make sense between runs in time order with nothing hidden. */
    val liftsVisible: Boolean get() = showLifts && sort == RunSort.TIME && !reversed && filter.isEmpty && !table
}

internal fun gradeColor(g: Grade): Color = when (g) {
    Grade.GREEN -> Color(0xFF43A047)
    Grade.BLUE -> Color(0xFF1E88E5)
    Grade.BLACK -> Color(0xFFE0E0E0) // black diamond; light so it shows on the dark theme
    Grade.DOUBLE -> Color(0xFFFF5252)
    Grade.FREERIDE -> Color(0xFFFFA726)
    Grade.UNRATED -> Color.Gray
}

private val since = listOf("Any time" to null, "7 days" to 7 * 86_400_000L, "30 days" to 30 * 86_400_000L)

/**
 * Sort chips (tap again to flip), view toggle, and filters: grade, jumps, trail search, plus
 * ski area, date and trail bests where [areas], [withDates] and [withBests] ask for them.
 */
@Composable
internal fun RunControls(
    st: RunListState,
    grades: List<Grade>,
    areas: List<String> = emptyList(),
    withDates: Boolean = false,
    withBests: Boolean = false,
    withLifts: Boolean = false,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ChipRow {
            FilterChip(selected = !st.table, onClick = { st.table = false }, label = { Text("List") })
            FilterChip(selected = st.table, onClick = { st.table = true }, label = { Text("Table") })
            Text("Sort", color = Palette.muted, fontSize = 13.sp, modifier = Modifier.padding(start = 6.dp))
            for (s in RunSort.entries) {
                val on = st.sort == s
                val arrow = if (!on) "" else if (s.highFirst != st.reversed) " ↓" else " ↑"
                FilterChip(selected = on, onClick = { st.tapSort(s) }, label = { Text(s.label + arrow) })
            }
        }
        ChipRow {
            val f = st.filter
            for (g in grades) {
                FilterChip(
                    selected = g in f.grades,
                    onClick = { st.filter = f.copy(grades = if (g in f.grades) f.grades - g else f.grades + g) },
                    leadingIcon = { Text("●", color = gradeColor(g)) },
                    label = { Text(g.label) },
                )
            }
            FilterChip(selected = f.jumpsOnly, onClick = { st.filter = f.copy(jumpsOnly = !f.jumpsOnly) }, label = { Text("Jumps") })
            if (withBests) FilterChip(selected = f.bestsOnly, onClick = { st.filter = f.copy(bestsOnly = !f.bestsOnly) }, label = { Text("★ Trail bests") })
            if (withLifts && !st.table) FilterChip(selected = st.showLifts, onClick = { st.showLifts = !st.showLifts }, label = { Text("Lifts") })
        }
        if (areas.size > 1) ChipRow {
            val f = st.filter
            for (a in areas) {
                FilterChip(
                    selected = a in f.areas,
                    onClick = { st.filter = f.copy(areas = if (a in f.areas) f.areas - a else f.areas + a) },
                    label = { Text(a) },
                )
            }
        }
        if (withDates) ChipRow {
            for ((label, ms) in since) {
                FilterChip(selected = st.filter.sinceMs == ms, onClick = { st.filter = st.filter.copy(sinceMs = ms) }, label = { Text(label) })
            }
        }
        OutlinedTextField(
            value = st.filter.text,
            onValueChange = { st.filter = st.filter.copy(text = it) },
            placeholder = { Text("Trail name") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ChipRow(content: @Composable () -> Unit) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

private val shortDay = SimpleDateFormat("MMM d", Locale.getDefault())
internal fun runDay(ms: Long): String = shortDay.format(Date(ms))

private fun bestText(b: Set<TrailBest>?) = if (b.isNullOrEmpty()) "" else "  ★ " + b.joinToString { it.label.lowercase() }

/** One run as a card. [withDay] adds the date (season list). */
@Composable
internal fun RunCard(r: RunItem, units: Units, bests: Set<TrailBest>?, withDay: Boolean, onOpen: () -> Unit) {
    val leg = r.leg
    Card(Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (r.grade != Grade.UNRATED || r.trail != null) Text("● ", color = gradeColor(r.grade))
                Text(
                    (if (withDay) "${runDay(r.dayStartMs)} · " else "") + "Run ${r.no}" + (r.trailLabel?.let { " · $it" } ?: ""),
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                "${units.alt(leg.verticalM)} down · ${units.dist(leg.distanceM)} · ${Units.duration(leg.durationS)} · ${r.steepestDeg.roundToInt()}° max",
                fontSize = 14.sp,
            )
            Text(
                "top ${units.speed(leg.maxSpeedMps)} · avg ${units.speed(leg.avgSpeedMps)}" +
                    (if (leg.jumps.isNotEmpty()) " · ${leg.jumps.size} jumps, best ${"%.2f s".format(r.bestAirS)}" else "") +
                    bestText(bests),
                color = Color.Gray, fontSize = 14.sp,
            )
        }
    }
}

private class Col(val title: String, val sort: RunSort?, val width: Dp)

/** Runs as a table; tap a column header to sort by it (again to flip). Scrolls sideways. */
@Composable
internal fun RunTable(
    runs: List<RunItem>,
    st: RunListState,
    units: Units,
    bests: Map<RunItem, Set<TrailBest>>,
    withDay: Boolean,
    onOpen: (RunItem) -> Unit,
) {
    val cols = buildList {
        add(Col("#", RunSort.TIME, if (withDay) 74.dp else 34.dp))
        add(Col("Trail", null, 150.dp))
        add(Col("Vert", RunSort.VERTICAL, 64.dp))
        add(Col("Top", RunSort.TOP, 64.dp))
        add(Col("Avg", RunSort.AVG, 64.dp))
        add(Col("Dist", RunSort.DISTANCE, 68.dp))
        add(Col("Time", RunSort.DURATION, 60.dp))
        add(Col("Steep", RunSort.STEEPEST, 52.dp))
        add(Col("Air", RunSort.AIR, 52.dp))
        add(Col("Turns", RunSort.TURNS, 56.dp))
        add(Col("Force", RunSort.FORCE, 56.dp))
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 6.dp)) {
            Row(Modifier.padding(horizontal = 8.dp)) {
                for (c in cols) {
                    val on = c.sort != null && st.sort == c.sort
                    val arrow = if (!on) "" else if (c.sort!!.highFirst != st.reversed) "↓" else "↑"
                    Text(
                        c.title + arrow,
                        color = if (on) Palette.accent else Palette.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.width(c.width).let { m -> c.sort?.let { s -> m.clickable { st.tapSort(s) } } ?: m }.padding(vertical = 6.dp),
                    )
                }
            }
            HorizontalDivider(color = Palette.panelHi)
            for (r in runs) {
                val leg = r.leg
                val cells = listOf(
                    if (withDay) "${runDay(r.dayStartMs)} ${r.no}" else "${r.no}",
                    (r.trailLabel ?: "–") + (if (bests[r].isNullOrEmpty()) "" else " ★"),
                    units.altShort(leg.verticalM),
                    units.speedShort(leg.maxSpeedMps),
                    units.speedShort(leg.avgSpeedMps),
                    units.dist(leg.distanceM),
                    Units.duration(leg.durationS),
                    "${r.steepestDeg.roundToInt()}°",
                    if (leg.jumps.isEmpty()) "–" else "%.1fs".format(r.bestAirS),
                    if (r.turns == 0) "–" else "${r.turns}",
                    gText(r.turnG),
                )
                Row(Modifier.clickable { onOpen(r) }.padding(horizontal = 8.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    cells.forEachIndexed { i, v ->
                        Row(Modifier.width(cols[i].width), verticalAlignment = Alignment.CenterVertically) {
                            if (i == 1) Text("● ", color = gradeColor(r.grade), fontSize = 12.sp)
                            Text(v, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            if (runs.isEmpty()) Text("No runs match.", color = Palette.muted, fontSize = 14.sp, modifier = Modifier.padding(12.dp))
        }
    }
}
