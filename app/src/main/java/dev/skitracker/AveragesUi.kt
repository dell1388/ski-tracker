package dev.skitracker

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.Averages
import dev.skitracker.core.DayRecord
import dev.skitracker.core.PassRef
import dev.skitracker.core.PisteKind
import dev.skitracker.core.PlaceAverage
import dev.skitracker.core.PlaceSort
import dev.skitracker.core.SeasonSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Open state and choices for the season's averages page. */
@Stable
class AveragesState {
    var open by mutableStateOf(false)
    var kind by mutableStateOf(PisteKind.RUN)
    var sort by mutableStateOf(PlaceSort.COUNT)
    var reversed by mutableStateOf(false)
    var area by mutableStateOf<String?>(null)
    var expanded by mutableStateOf<String?>(null)

    fun tapSort(s: PlaceSort) {
        if (sort == s) reversed = !reversed else { sort = s; reversed = false }
    }
}

private fun mark(p: PlaceAverage): Color = if (p.kind == PisteKind.LIFT) Palette.lift else p.detail?.let(::difficultyColor) ?: Color.Gray

/** Every trail and lift of the season with its average time and speed; tap one for each time. */
@Composable
internal fun SeasonAverages(s: SeasonSummary, units: Units, st: AveragesState) {
    val all by produceState<List<PlaceAverage>?>(null, s) { value = withContext(Dispatchers.Default) { Averages.of(s.days) } }
    val areas = remember(all) { all.orEmpty().mapNotNull { it.area }.distinct().sorted() }
    val area = st.area?.takeIf { it in areas }
    val shown = remember(all, st.kind, st.sort, st.reversed, area) {
        Averages.sort(all.orEmpty().filter { it.kind == st.kind && (area == null || it.area == area) }, st.sort, st.reversed)
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { st.open = false }) { Text("← Season") }
                Text("Averages · ${s.label}", fontWeight = FontWeight.SemiBold)
            }
        }
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                FilterChip(selected = st.kind == PisteKind.RUN, onClick = { st.kind = PisteKind.RUN }, label = { Text("Trails") })
                FilterChip(selected = st.kind == PisteKind.LIFT, onClick = { st.kind = PisteKind.LIFT }, label = { Text("Lifts") })
                Text("Sort", color = Palette.muted, fontSize = 13.sp, modifier = Modifier.padding(start = 6.dp))
                for (by in PlaceSort.entries) {
                    val on = st.sort == by
                    val arrow = if (!on) "" else if (by.highFirst != st.reversed) " ↓" else " ↑"
                    FilterChip(selected = on, onClick = { st.tapSort(by) }, label = { Text(by.label + arrow) })
                }
            }
        }
        if (areas.size > 1) item {
            Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
                for (a in areas) FilterChip(selected = area == a, onClick = { st.area = if (area == a) null else a }, label = { Text(a) })
            }
        }
        item {
            Text(
                if (st.kind == PisteKind.RUN) "Time is for the stretch you ski most, stops left out. Speed is while moving, from every trip."
                else "Time from boarding to the top, stoppages included. Speed is while moving.",
                color = Palette.muted, fontSize = 13.sp,
            )
        }
        val unnamed = s.days.count { it.trails == null && it.summary.legs.isNotEmpty() }
        if (unnamed > 0) item {
            Text(
                if (unnamed == 1) "1 day isn't counted: it has no trail names yet. Open it once with a connection."
                else "$unnamed days aren't counted: they have no trail names yet. Open them once with a connection.",
                color = Palette.warn, fontSize = 13.sp,
            )
        }
        items(shown, key = ::keyOf) { p ->
            val k = keyOf(p)
            PlaceCard(p, units, withArea = areas.size > 1 && area == null, expanded = st.expanded == k) { st.expanded = if (st.expanded == k) null else k }
        }
        if (shown.isEmpty()) item {
            Text(
                if (all == null) "Loading…" else "Nothing here yet. Open a day once with a connection to fetch its trail and lift names.",
                color = Color.Gray, fontSize = 14.sp,
            )
        }
    }
}

/** Two ski areas can both lack a name and have a trail of the same name, so the first pass tells them apart. */
private fun keyOf(p: PlaceAverage) = "${p.kind}/${p.name.lowercase()}/${p.passes.first().pass.startMs}"

/** How many of the latest trips a card lists. */
private const val LISTED = 25

@Composable
private fun PlaceCard(p: PlaceAverage, units: Units, withArea: Boolean, expanded: Boolean, onToggle: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onToggle)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("● ", color = mark(p))
                Text(p.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text("${p.count}×", color = Palette.muted, fontSize = 14.sp)
            }
            Text("${Units.duration(p.avgTimeS)} · ${units.speed(p.avgSpeedMps)}", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            val more = listOfNotNull(
                p.area?.takeIf { withArea },
                "time from ${p.usual.size} of ${p.count}".takeIf { p.usual.size < p.count },
                if (p.kind == PisteKind.RUN) "quickest ${Units.duration(p.quickest.pass.timeS)} · best top ${units.speed(p.topSpeedMps)}" else null,
                p.avgWaitS?.let { "avg line ${Units.duration(it)}" },
            )
            if (more.isNotEmpty()) Text(more.joinToString(" · "), color = Color.Gray, fontSize = 14.sp)
            if (expanded) Trips(p, units)
        }
    }
}

@Composable
private fun Trips(p: PlaceAverage, units: Units) {
    fun day(r: PassRef) = SessionStore.shortDay(r.day.summary.startMs, r.day.zone)
    val usual = p.usual.takeLast(LISTED)
    if (usual.size > 1) {
        Text(if (p.kind == PisteKind.RUN) "Time down" else "Ride time", color = Palette.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
        BarChart(
            usual.map { it.pass.timeS / 60 }, usual.map { day(it) }, if (p.kind == PisteKind.RUN) Palette.run else Palette.lift,
            { String.format("%.1f", it) }, highlight = if (p.kind == PisteKind.RUN) usual.indexOf(p.quickest) else -1, height = 110,
        )
    }
    val what = if (p.kind == PisteKind.RUN) "run" else "ride"
    for (r in p.passes.takeLast(LISTED)) {
        Text(
            "${day(r)} $what ${r.pass.no}: ${Units.duration(r.pass.timeS)} · avg ${units.speed(r.pass.avgSpeedMps)}" +
                (if (r !in p.usual) " · other part" else "") + (if (p.kind == PisteKind.RUN && r === p.quickest) "  ★ quickest" else ""),
            fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp),
        )
    }
    if (p.count > LISTED) Text("and ${p.count - LISTED} before that", color = Palette.muted, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
}

/** One day's averages as a small table: nothing without named trails or lifts. */
@Composable
internal fun DayAverages(rec: DayRecord, units: Units) {
    val all by produceState<List<PlaceAverage>>(emptyList(), rec) { value = withContext(Dispatchers.Default) { Averages.sort(Averages.ofDay(rec), PlaceSort.COUNT) } }
    if (all.isEmpty()) return
    var everything by remember(rec.id) { mutableStateOf(false) }
    ChartCard("Averages", "time · ${units.speedUnit}") {
        val short = 4
        val (lifts, trails) = all.partition { it.kind == PisteKind.LIFT }
        for ((title, places) in listOf("Trails" to trails, "Lifts" to lifts)) {
            if (places.isEmpty()) continue
            if (places === lifts && trails.isNotEmpty()) HorizontalDivider(color = Palette.panelHi)
            // Rides add up to the day's lifts; a run can be on several trails.
            Text(if (places === lifts) "$title · ${lifts.sumOf { it.count }}" else title, color = Palette.muted, fontSize = 12.sp)
            for (p in if (everything) places else places.take(short)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("● ", color = mark(p), fontSize = 12.sp)
                    Text(p.name, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text("${p.count}×", color = Palette.muted, fontSize = 13.sp, textAlign = TextAlign.End, modifier = Modifier.width(34.dp))
                    Text(Units.duration(p.avgTimeS), fontSize = 14.sp, textAlign = TextAlign.End, modifier = Modifier.width(74.dp))
                    Text(units.speedShort(p.avgSpeedMps), fontSize = 14.sp, textAlign = TextAlign.End, modifier = Modifier.width(36.dp))
                }
            }
        }
        if (trails.size > short || lifts.size > short) {
            TextButton(onClick = { everything = !everything }) { Text(if (everything) "Show less" else "Show all ${all.size}") }
        }
    }
}
