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
import dev.skitracker.core.DayRecord
import dev.skitracker.core.RunRef
import dev.skitracker.core.Season
import dev.skitracker.core.SeasonSummary
import dev.skitracker.core.TrailHistory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private fun day(d: DayRecord) = SessionStore.shortDay(d.summary.startMs, d.zone)
private fun day(r: RunRef) = SessionStore.shortDay(r.dayStartMs, r.zone)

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
    var loading by remember { mutableStateOf("Loading…") }
    val seasons by produceState<List<SeasonSummary>?>(null) {
        value = withContext(Dispatchers.IO) {
            val ids = SessionStore.list(ctx)
            Season.bySeason(ids.mapIndexed { i, id ->
                ensureActive()
                if (i > 0 && ids.size > 5) loading = "Loading day ${i + 1} of ${ids.size}…"
                SessionStore.record(ctx, id)
            })
        }
    }
    var pick by remember { mutableStateOf(0) }
    var openTrail by remember { mutableStateOf<String?>(null) }

    val list = seasons
    if (runs.open && !list.isNullOrEmpty()) {
        BackHandler { runs.open = false }
        SeasonRuns(list[pick.coerceIn(0, list.size - 1)], units, runs, onOpenRun)
        return
    }
    if (runs.averages.open && !list.isNullOrEmpty()) {
        BackHandler { runs.averages.open = false }
        SeasonAverages(list[pick.coerceIn(0, list.size - 1)], units, runs.averages)
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) TextButton(onClick = onBack) { Text("← Back") }
        Text("Season", fontSize = 24.sp, fontWeight = FontWeight.Bold)
    }
    when {
        list == null -> Text(loading, color = Color.Gray)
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
                    val totals = remember(s) {
                        val per = s.days.map { dev.skitracker.core.Timeline.totals(dev.skitracker.core.Timeline.of(it.summary)) }
                        dev.skitracker.core.Activity.entries.associateWith { a -> per.sumOf { it[a] ?: 0.0 } }
                    }
                    TimeSplit(totals)
                }
                item {
                    Card(Modifier.fillMaxWidth().clickable { runs.averages.open = true }) {
                        Column(Modifier.padding(12.dp)) {
                            Text("Trail and lift averages →", fontWeight = FontWeight.SemiBold)
                            Text("Your average time and speed on each one", color = Color.Gray, fontSize = 14.sp)
                        }
                    }
                }

                if (s.days.size > 1) item {
                    ChartCard("Vertical by day") {
                        BarChart(
                            s.days.map { it.summary.totalVerticalM }, s.days.map { day(it) },
                            Palette.run, { units.altShort(it) },
                            highlight = s.days.indexOf(s.bestDay),
                        )
                    }
                }
                if (s.days.size > 1) item {
                    ChartCard("Top speed by day", units.speedUnit) {
                        val tops = s.days.map { it.summary.topSpeedMps }
                        BarChart(tops, s.days.map { day(it) }, Palette.warn, { units.speedShort(it) },
                            highlight = tops.indexOf(tops.max()))
                    }
                }

                if (list.size > 1) item {
                    val old = list.reversed()
                    ChartCard("Seasons compared", "vertical") {
                        BarChart(old.map { it.totalVerticalM }, old.map { it.label }, Palette.run, { units.altShort(it) },
                            highlight = old.indexOf(s))
                    }
                }
                if (list.size > 1) item {
                    val old = list.reversed()
                    ChartCard("Days per season") {
                        BarChart(old.map { it.dayCount.toDouble() }, old.map { it.label }, Palette.good, { "${it.toInt()}" },
                            highlight = old.indexOf(s))
                    }
                }
                item { SeasonHeatMap(s, units) }
                item { Header("Segments") }
                item {
                    val all = remember(list) { list.flatMap { it.days } }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { SegmentBoards(all, units, onOpenDay) }
                }
                item { Header("Badges") }
                item {
                    val all = remember(list) { list.flatMap { it.days } }
                    val badges = remember(all) {
                        val cond = all.mapNotNull { d -> ConditionsRepo.cached(ctx, d.id)?.let { d.id to it } }.toMap()
                        dev.skitracker.core.Badges.evaluate(all, conditions = cond)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { BadgeList(badges) }
                }
                item { Header("By mountain") }
                val byArea = s.days.groupBy { it.area ?: "Unknown area" }.toList().sortedByDescending { it.second.size }
                items(byArea, key = { "area/" + it.first }) { (area, days) ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text("$area · ${days.size} day${if (days.size == 1) "" else "s"}", fontWeight = FontWeight.SemiBold)
                            Text(
                                "${days.sumOf { it.summary.runCount }} runs · ${units.alt(days.sumOf { it.summary.totalVerticalM })} · top ${units.speed(days.maxOf { it.summary.topSpeedMps })}",
                                color = Color.Gray, fontSize = 14.sp,
                            )
                        }
                    }
                }
                item { PassValue(s, units) }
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
                                Text("${SessionStore.title(d.summary.startMs, d.zone)} · ${d.summary.runCount} runs", color = Color.Gray, fontSize = 14.sp)
                            }
                        }
                    }
                }

                item { Header("Top 5 by speed") }
                items(s.topBySpeed()) { r -> RunRow(units.speed(r.leg.maxSpeedMps), r, onOpenDay) }

                item { Header("Trails") }
                if (s.trails.isNotEmpty()) item {
                    Text("Whole runs, by the trail they were mostly on", color = Color.Gray, fontSize = 14.sp)
                }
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
            Text("${r.trail ?: "Run ${r.runNo}"} · ${day(r)}", color = Color.Gray, fontSize = 14.sp)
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
                        t.runs.map { it.leg.durationS / 60 }, t.runs.map { day(it) }, Palette.run,
                        { String.format("%.1f", it) }, highlight = t.runs.indexOf(t.quickestDescent), height = 110,
                    )
                }
                for (r in t.runs) {
                    val marks = buildList {
                        if (r === t.fastestTopSpeed) add("fastest")
                        if (r === t.quickestDescent) add("quickest")
                    }
                    Text(
                        "${day(r)} run ${r.runNo}: ${Units.duration(r.leg.durationS)} · top ${units.speed(r.leg.maxSpeedMps)} · avg ${units.speed(r.leg.avgSpeedMps)}" +
                            if (marks.isNotEmpty()) "  ★ ${marks.joinToString()}" else "",
                        fontSize = 14.sp,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
    }
}

/** Open state and choices for the season-wide run list, and the averages page beside it. */
@androidx.compose.runtime.Stable
class SeasonRunsState {
    var open by mutableStateOf(false)
    val list = RunListState()
    val averages = AveragesState()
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

/** What the season pass cost per day and per vertical, once you enter its price. */
@Composable
private fun PassValue(s: SeasonSummary, units: Units) {
    val ctx = LocalContext.current
    var text by remember(s.label) {
        mutableStateOf(Settings.passPrice(ctx, s.label).takeIf { it > 0 }?.let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() } ?: "")
    }
    val price = text.replace(",", "").toDoubleOrNull() ?: 0.0
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Pass value", fontWeight = FontWeight.SemiBold)
            androidx.compose.material3.OutlinedTextField(
                value = text,
                onValueChange = { v -> text = v.filter { it.isDigit() || it == '.' || it == ',' }; Settings.setPassPrice(ctx, s.label, text.replace(",", "").toDoubleOrNull() ?: 0.0) },
                label = { Text("What the ${s.label} pass cost") },
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth(),
            )
            if (price > 0 && s.dayCount > 0) {
                val per = if (units.imperial) 10_000 / 3.28084 else 1000.0
                Text(
                    String.format(java.util.Locale.US, "%.2f per day · %.2f per run · %.2f per %s vertical",
                        price / s.dayCount, price / s.runCount.coerceAtLeast(1), price / (s.totalVerticalM / per).coerceAtLeast(1e-9),
                        if (units.imperial) "10,000 ft" else "1,000 m"),
                    fontSize = 14.sp,
                )
            } else {
                Text("Enter the price to see what each day cost", color = Color.Gray, fontSize = 14.sp)
            }
        }
    }
}
