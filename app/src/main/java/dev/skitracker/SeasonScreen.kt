package dev.skitracker

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.RunRef
import dev.skitracker.core.Season
import dev.skitracker.core.SeasonSummary
import dev.skitracker.core.TrailHistory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val shortDate = SimpleDateFormat("MMM d", Locale.getDefault())
private fun day(ms: Long) = shortDate.format(Date(ms))

@Composable
internal fun SeasonScreen(
    units: Units,
    onBack: (() -> Unit)?,
    onOpenDay: (String) -> Unit,
    runs: SeasonRunsState = remember { SeasonRunsState() },
    onOpenRun: (String, Int) -> Unit = { d, _ -> onOpenDay(d) },
) {
    val ctx = LocalContext.current
    // Trail names come from each day's cached OpenStreetMap data (fetched when the day is opened).
    val seasons by produceState<List<SeasonSummary>?>(null) {
        value = withContext(Dispatchers.IO) { Season.bySeason(SessionStore.list(ctx).map { PisteRepo.day(ctx, it) }) }
    }
    var pick by remember { mutableStateOf(0) }
    var openTrail by remember { mutableStateOf<String?>(null) }

    val list = seasons
    if (runs.open && !list.isNullOrEmpty()) {
        BackHandler { runs.open = false }
        SeasonRuns(list[pick.coerceIn(0, list.size - 1)], units, runs, onOpenRun)
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) TextButton(onClick = onBack) { Text("← Back") }
        Text("Season", fontSize = 24.sp, fontWeight = FontWeight.Bold)
    }
    when {
        list == null -> Text("Loading…", color = Color.Gray)
        list.isEmpty() -> Text("No days recorded yet.", color = Color.Gray)
        else -> {
            val s = list[pick.coerceIn(0, list.size - 1)]
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                if (list.size > 1) item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(list.size) { i ->
                            FilterChip(selected = i == pick, onClick = { pick = i; openTrail = null }, label = { Text(list[i].label) })
                        }
                    }
                }
                item {
                    StatGrid(
                        listOf(
                            "Days" to "${s.dayCount}",
                            "Runs" to "${s.runCount}",
                            "Vertical" to units.alt(s.totalVerticalM),
                            "Distance" to units.dist(s.distanceM),
                            "Top speed" to units.speed(s.fastestRun?.leg?.maxSpeedMps ?: 0.0),
                            "Lifts" to "${s.liftCount}",
                            "Jumps" to "${s.jumpCount}",
                            "Best air" to (s.biggestAir?.let { String.format("%.2f s", it.second.airtimeS) } ?: "–"),
                        ),
                    )
                }
                item {
                    val other = (s.activeS - s.runTimeS - s.liftTimeS - s.liftWaitS).coerceAtLeast(0.0)
                    TimeSplit(s.runTimeS, s.liftTimeS, s.liftWaitS, other, s.skiingFraction)
                }

                if (s.days.size > 1) item {
                    ChartCard("Vertical by day") {
                        BarChart(
                            s.days.map { it.summary.totalVerticalM }, s.days.map { day(it.summary.startMs) },
                            Palette.run, { units.altShort(it) },
                            highlight = s.days.indexOf(s.bestDay),
                        )
                    }
                }
                if (s.days.size > 1) item {
                    ChartCard("Top speed by day", units.speedUnit) {
                        val tops = s.days.map { it.summary.topSpeedMps }
                        BarChart(tops, s.days.map { day(it.summary.startMs) }, Palette.warn, { units.speedShort(it) },
                            highlight = tops.indexOf(tops.max()))
                    }
                }

                item {
                    Card(Modifier.fillMaxWidth().clickable { runs.open = true }) {
                        Column(Modifier.padding(12.dp)) {
                            Text("All ${s.runCount} runs →", fontWeight = FontWeight.SemiBold)
                            Text("Sort and filter every run, with your best on each trail", color = Color.Gray, fontSize = 14.sp)
                        }
                    }
                }

                item { Header("Best runs") }
                val bests = listOfNotNull(
                    s.fastestRun?.let { "Fastest" to it to units.speed(it.leg.maxSpeedMps) },
                    s.biggestRun?.let { "Most vertical" to it to units.alt(it.leg.verticalM) },
                    s.longestRun?.let { "Longest" to it to units.dist(it.leg.distanceM) },
                    s.biggestAir?.let { "Biggest air" to it.first to String.format("%.2f s", it.second.airtimeS) },
                )
                items(bests) { (labelRun, value) ->
                    val (label, run) = labelRun
                    RunRow("$label · $value", run, onOpenDay)
                }
                s.bestDay?.let { d ->
                    item {
                        Card(Modifier.fillMaxWidth().clickable { onOpenDay(d.id) }) {
                            Column(Modifier.padding(12.dp)) {
                                Text("Biggest day · ${units.alt(d.summary.totalVerticalM)}", fontWeight = FontWeight.SemiBold)
                                Text("${SessionStore.title(d.summary.startMs)} · ${d.summary.runCount} runs", color = Color.Gray, fontSize = 14.sp)
                            }
                        }
                    }
                }

                item { Header("Top 5 by speed") }
                items(s.topBySpeed()) { r -> RunRow(units.speed(r.leg.maxSpeedMps), r, onOpenDay) }

                item { Header("Trails") }
                if (s.trails.isEmpty()) item {
                    Text("Open a day once with a connection to fetch its trail names.", color = Color.Gray, fontSize = 14.sp)
                }
                items(s.trails, key = { it.name }) { t ->
                    TrailCard(t, units, expanded = openTrail == t.name, onToggle = { openTrail = if (openTrail == t.name) null else t.name })
                }
            }
        }
    }
}

@Composable
private fun Header(text: String) {
    Text(text, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
}

@Composable
private fun RunRow(title: String, r: RunRef, onOpenDay: (String) -> Unit) {
    Card(Modifier.fillMaxWidth().clickable { onOpenDay(r.dayId) }) {
        Column(Modifier.padding(12.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text("${r.trail ?: "Run ${r.runNo}"} · ${day(r.dayStartMs)}", color = Color.Gray, fontSize = 14.sp)
        }
    }
}

/** Same trail over time: every run on it this season, with the bests marked. */
@Composable
private fun TrailCard(t: TrailHistory, units: Units, expanded: Boolean, onToggle: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onToggle)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                t.detail?.let { Text("● ", color = difficultyColor(it)) }
                Text("${t.name} · ${t.count}×", fontWeight = FontWeight.SemiBold)
            }
            Text(
                "best top ${units.speed(t.fastestTopSpeed.leg.maxSpeedMps)} · quickest ${Units.duration(t.quickestDescent.leg.durationS)}",
                color = Color.Gray, fontSize = 14.sp,
            )
            if (expanded) {
                if (t.runs.size > 1) {
                    Text("Time down, each run", color = Palette.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                    BarChart(
                        t.runs.map { it.leg.durationS / 60 }, t.runs.map { day(it.dayStartMs) }, Palette.run,
                        { String.format("%.1f", it) }, highlight = t.runs.indexOf(t.quickestDescent), height = 110,
                    )
                }
                for (r in t.runs) {
                    val marks = buildList {
                        if (r === t.fastestTopSpeed) add("fastest")
                        if (r === t.quickestDescent) add("quickest")
                    }
                    Text(
                        "${day(r.dayStartMs)} run ${r.runNo}: ${Units.duration(r.leg.durationS)} · top ${units.speed(r.leg.maxSpeedMps)} · avg ${units.speed(r.leg.avgSpeedMps)}" +
                            if (marks.isNotEmpty()) "  ★ ${marks.joinToString()}" else "",
                        fontSize = 14.sp,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
    }
}

/** Open state and choices for the season-wide run list. */
@androidx.compose.runtime.Stable
class SeasonRunsState {
    var open by mutableStateOf(false)
    val list = RunListState()
}

/** Every run of the season: sort, filter (grade, trail, jumps, area, date, trail bests). */
@Composable
private fun SeasonRuns(s: SeasonSummary, units: Units, state: SeasonRunsState, onOpenRun: (String, Int) -> Unit) {
    val st = state.list
    val items = remember(s) { s.days.flatMap { dev.skitracker.core.RunQuery.fromDay(it, it.area) } }
    val bests = remember(items) { dev.skitracker.core.RunQuery.trailBests(items) }
    val grades = remember(items) { items.map { it.grade }.distinct().sortedBy { it.ordinal } }
    val areas = remember(items) { items.mapNotNull { it.area }.distinct().sorted() }
    val shown = remember(items, st.filter, st.sort, st.reversed) {
        dev.skitracker.core.RunQuery.apply(items, st.filter, st.sort, st.reversed, bests)
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { state.open = false }) { Text("← Season") }
                Text("Runs · ${shown.size} of ${items.size}", fontWeight = FontWeight.SemiBold)
            }
        }
        item { RunControls(st, grades, areas, withDates = true, withBests = true) }
        if (st.table) {
            item { RunTable(shown, st, units, bests, withDay = true) { onOpenRun(it.dayId, it.no) } }
        } else {
            items(shown, key = { "${it.dayId}/${it.no}" }) { r ->
                RunCard(r, units, bests[r], withDay = true) { onOpenRun(r.dayId, r.no) }
            }
            if (shown.isEmpty()) item { Text("No runs match.", color = Color.Gray, fontSize = 14.sp) }
        }
    }
}
