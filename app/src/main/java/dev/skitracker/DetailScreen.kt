package dev.skitracker

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.DayRecord
import dev.skitracker.core.Insights
import dev.skitracker.core.LegType
import dev.skitracker.core.RunQuery
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.SharedDay
import dev.skitracker.core.TrailMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private sealed interface TrailState {
    data object Loading : TrailState
    data object Done : TrailState
    data class Failed(val why: String) : TrailState
}

@Composable
internal fun DetailScreen(
    id: String, units: Units, onBack: () -> Unit, onDeleted: () -> Unit, initialRun: Int? = null, onEdit: () -> Unit = {},
    onCompare: () -> Unit = {},
    /** Today's stats so far, for the recording page; [liveHeader] then takes the place of the title. */
    live: SessionSummary? = null, liveHeader: (@Composable () -> Unit)? = null,
) {
    val ctx = LocalContext.current
    CompositionLocalProvider(LocalDayZone provides SessionStore.zone(ctx, id)) { Detail(id, units, onBack, onDeleted, initialRun, onEdit, onCompare, live, liveHeader) }
}

@Composable
private fun Detail(
    id: String, units: Units, onBack: () -> Unit, onDeleted: () -> Unit, initialRun: Int?, onEdit: () -> Unit, onCompare: () -> Unit,
    live: SessionSummary?, liveHeader: (@Composable () -> Unit)?,
) {
    val zone = LocalDayZone.current
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var day by remember(id) { mutableStateOf(live?.let { DayRecord(id, it) }) }
    var mapTriedMs by remember(id) { mutableStateOf(0L) }
    var trailState by remember(id) { mutableStateOf<TrailState>(TrailState.Loading) }
    var attempt by remember(id) { mutableIntStateOf(0) }
    var confirmDelete by remember { mutableStateOf(false) }
    var sharing by remember(id) { mutableStateOf(false) }
    var sending by remember(id) { mutableStateOf(false) }

    LaunchedEffect(id, attempt, live) {
        val d = withContext(Dispatchers.IO) { if (live != null) PisteRepo.day(ctx, id, live) else PisteRepo.day(ctx, id) }
        day = d
        val enough = d.summary.legs.isEmpty() || (d.trails != null && !withContext(Dispatchers.IO) { PisteRepo.outgrown(ctx, id, d.summary) })
        if (enough) { trailState = TrailState.Done; return@LaunchedEffect }
        if (live != null) {
            // The live page comes by every 30 s: ask the map server now and then, and for the ground still ahead.
            if (System.currentTimeMillis() - mapTriedMs < 5 * 60_000) return@LaunchedEffect
            mapTriedMs = System.currentTimeMillis()
        }
        if (d.trails == null) trailState = TrailState.Loading
        val r = withContext(Dispatchers.IO) { PisteRepo.fetch(ctx, id, d.summary, if (live != null) 3_000.0 else 500.0) }
        r.onSuccess { pistes ->
            day = d.copy(trails = withContext(Dispatchers.Default) { TrailMatcher.match(d.summary, pistes) }, area = withContext(Dispatchers.IO) { PisteRepo.area(ctx, id) })
            trailState = TrailState.Done
        }.onFailure { trailState = if (d.trails != null) TrailState.Done else TrailState.Failed(it.message ?: "No connection") }
    }

    var cond by remember(id) { mutableStateOf<dev.skitracker.core.Conditions?>(null) }
    var condFailed by remember(id) { mutableStateOf<String?>(null) }
    var condAttempt by remember(id) { mutableIntStateOf(0) }
    // Weather saved while the day was still going is fetched again: hourly on the recording page, once for a finished day.
    LaunchedEffect(id, condAttempt, day?.summary?.track?.isNotEmpty(), live?.let { it.endMs / 3_600_000 }) {
        val d = day ?: return@LaunchedEffect
        cond = withContext(Dispatchers.IO) { ConditionsRepo.cached(ctx, id) }
        val from = if (live != null) System.currentTimeMillis() - 3_600_000 else d.summary.endMs
        val old = withContext(Dispatchers.IO) { ConditionsRepo.olderThan(ctx, id, from) }
        if ((cond != null && !old) || d.summary.track.isEmpty()) return@LaunchedEffect
        condFailed = null
        withContext(Dispatchers.IO) { ConditionsRepo.fetch(ctx, id, d.summary) }
            .onSuccess { cond = it }.onFailure { if (cond == null) condFailed = it.message ?: "No connection" }
    }

    val rec = day ?: run { Text("Loading…", color = Color.Gray); return }
    val s = rec.summary
    val growing = live != null || SessionStore.isRecording(id)
    val runs = remember(s) { Insights.runs(s) }
    val highlights = remember(s) { Insights.highlights(s, runs, zone ?: java.time.ZoneId.systemDefault()) }
    var openRun by rememberSaveable(id) { mutableStateOf(initialRun) }
    val items = remember(rec) { RunQuery.fromDay(rec, rec.area) }
    val bests = remember(items) { RunQuery.trailBests(items) }
    val st = remember(id) { RunListState() }
    val grades = remember(items) { items.map { it.grade }.distinct().sortedBy { it.ordinal } }
    val shown = remember(items, st.filter, st.sort, st.reversed) { RunQuery.apply(items, st.filter, st.sort, st.reversed, bests) }

    val graphs = rememberChartZoom(id)

    openRun?.let { no ->
        val r = runs.firstOrNull { it.no == no }
        if (r != null) {
            BackHandler { openRun = null }
            val legIndex = s.legs.indexOf(r.leg)
            RunScreen(id, s, r, rec.trails?.getOrNull(legIndex), units, onBack = { openRun = null })
            return
        }
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        if (liveHeader != null) item { liveHeader() } else item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("← Back") }
                Text(SessionStore.title(s.startMs, zone) + if (SessionStore.isDemo(ctx, id)) " · demo" else "", fontWeight = FontWeight.SemiBold)
            }
        }
        item {
            StatGrid(
                listOf(
                    "Runs" to "${s.runCount}",
                    "Vertical" to units.alt(s.totalVerticalM),
                    "Top speed" to units.speed(s.topSpeedMps),
                    "Avg speed" to units.speed(s.avgRunSpeedMps),
                    "Lifts" to "${s.liftCount}",
                    "First lift" to (s.firstLiftMs?.let { dayClock(it) } ?: "–"),
                    "Peak" to units.alt(s.maxAltM),
                    "Base" to units.alt(s.minAltM),
                    "Jumps" to "${s.jumpCount}",
                    "Best air" to if (s.jumpCount > 0) String.format("%.2f s", s.longestAirS) else "–",
                    "Distance" to units.dist(s.runDistanceM),
                    "Wipeouts" to wipeoutCount(s),
                ),
            )
        }
        item { AltitudeProfile(s, units, graphs) }
        // Not while the files are still being written.
        if (s.track.size >= 2) item {
            if (growing) Text("Stop recording to edit segments. Starting again adds to the same day.", color = Palette.muted, fontSize = 13.sp)
            else OutlinedButton(onClick = onEdit, modifier = Modifier.fillMaxWidth()) {
                Text(if (SessionStore.edits(ctx, id).isEmpty()) "Edit segments" else "Edit segments (edited)")
            }
        }
        if (!growing && SharedDay.hasSkiing(s)) item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = onCompare, modifier = Modifier.weight(1f)) { Text("Compare") }
                OutlinedButton(onClick = { sending = true }, modifier = Modifier.weight(1f)) { Text("Send to a friend") }
            }
        }
        item { ConditionsCard(cond, condFailed, units, onRetry = { condAttempt++ }) }
        item { TimeSplit(remember(s) { dev.skitracker.core.Timeline.totals(dev.skitracker.core.Timeline.of(s)) }) }
        item { Highlights(highlights) }
        if (s.wipeouts.isNotEmpty()) item { WipeoutsCard(s, rec.trails, units) { openRun = it } }
        item { DayReplay(id, s, rec.trails, units) }
        item { SpeedOverDay(s, units, graphs) }
        item { RunComparison(s, runs, units) }
        item { SpeedSpread(s, units) }
        item { VerticalByHour(s, units) }
        item { DayAverages(rec, units) }
        if (s.hasMotion) {
            item { TurnsCard(s, units) }
            item { FatigueCard(s) }
        }
        item { Text(if (st.liftsVisible) "Runs and lifts" else "Runs · ${shown.size} of ${items.size}", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp)) }
        item {
            val trailText = when (val t = trailState) {
                TrailState.Loading -> "Matching trails on OpenStreetMap…"
                TrailState.Done -> if (rec.trails?.any { it != null } == true) "Trail names from OpenStreetMap" else "No mapped trails here"
                is TrailState.Failed -> "Couldn't get trail names: ${t.why}"
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Altitude from ${if (s.altitudeSource.name == "BAROMETER") "barometer + GPS" else "GPS only"} · $trailText",
                    color = Color.Gray, fontSize = 13.sp, modifier = Modifier.weight(1f),
                )
                if (trailState is TrailState.Failed) TextButton(onClick = { attempt++ }) { Text("Retry") }
            }
        }

        if (items.isNotEmpty()) item { RunControls(st, grades, withLifts = true) }
        if (st.table) {
            item { RunTable(shown, st, units, bests, withDay = false) { openRun = it.no } }
        } else if (!st.liftsVisible) {
            items(shown, key = { it.no }) { r -> RunCard(r, units, bests[r], withDay = false) { openRun = r.no } }
            if (shown.isEmpty()) item { Text("No runs match.", color = Color.Gray, fontSize = 14.sp) }
        } else {
            var runNo = 0
            val legs = s.legs.mapIndexed { i, leg -> Triple(if (leg.type == LegType.RUN) ++runNo else 0, leg, rec.trails?.getOrNull(i)) }
            items(legs) { (n, leg, trails) ->
                if (leg.type == LegType.RUN) {
                    val r = items.firstOrNull { it.no == n }
                    if (r != null) RunCard(r, units, bests[r], withDay = false) { openRun = n }
                    return@items
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        when (leg.type) {
                            LegType.LIFT -> Text(
                                "${trails?.label ?: "Lift"} · ${units.alt(leg.verticalM)} up · ride ${Units.duration(leg.durationS)}" +
                                    if (leg.waitS > 0) " · wait ${Units.duration(leg.waitS)}" else "",
                                color = Color.Gray, fontSize = 14.sp,
                            )
                            else -> Text(
                                "Climb · ${units.alt(leg.verticalM)} up · ${Units.duration(leg.durationS)}",
                                color = Color.Gray, fontSize = 14.sp,
                            )
                        }
                    }
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = {
                    scope.launch {
                        val uri = withContext(Dispatchers.IO) { runCatching { SessionStore.exportGpx(ctx, id, s) }.getOrNull() }
                        if (uri == null) { sayFailed(ctx, "Couldn't make the GPX file"); return@launch }
                        val send = Intent(Intent.ACTION_SEND)
                            .setType("application/gpx+xml")
                            .putExtra(Intent.EXTRA_STREAM, uri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        ctx.startActivity(Intent.createChooser(send, "Export GPX"))
                    }
                }) { Text("Export GPX") }
                OutlinedButton(onClick = { sharing = true }) { Text("Picture") }
                if (!growing) OutlinedButton(onClick = { confirmDelete = true }) { Text("Delete") }
            }
        }
        val raw = if (growing) emptyList() else SessionStore.rawFiles(ctx, id)
        if (raw.isNotEmpty()) item {
            var copying by remember(id) { mutableStateOf(false) }
            OutlinedButton(enabled = !copying, onClick = {
                copying = true
                scope.launch {
                    val uris = withContext(Dispatchers.IO) { runCatching { ArrayList(SessionStore.exportRaw(ctx, id)) }.getOrNull() }
                    copying = false
                    if (uris.isNullOrEmpty()) { sayFailed(ctx, "Couldn't copy the raw log"); return@launch }
                    val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
                    else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    send.setType("application/gzip").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    ctx.startActivity(Intent.createChooser(send, "Export raw log"))
                }
            }) { Text(String.format("Export raw log (%s%.1f MB)", if (raw.size > 1) "${raw.size} files, " else "", raw.sumOf { it.length() } / 1e6)) }
        }
        // Undoing it needs no raw log: those may have been cleared since.
        if (!growing && (raw.isNotEmpty() || SessionStore.motionRebuilt(ctx, id))) item {
            var busy by remember(id) { mutableStateOf(false) }
            val rebuilt = remember(id, attempt, busy) { SessionStore.motionRebuilt(ctx, id) }
            OutlinedButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        try {
                            if (rebuilt) SessionStore.dropRebuilt(ctx, id) else SessionStore.rebuildMotion(ctx, id)
                            true
                        } catch (e: Exception) { android.util.Log.w("Frostbyte", "Rebuild failed", e); false } catch (e: OutOfMemoryError) { false }
                    }
                    busy = false
                    if (ok) { attempt++; DataEvents.changed() } else sayFailed(ctx, "Couldn't rebuild the turns")
                }
            }) { Text(if (busy) "Working…" else if (rebuilt) "Use the turns as recorded" else "Rebuild turns from the raw log") }
        }
    }

    if (sharing) ShareDialog(s, rec.area, units, onClose = { sharing = false })

    if (sending) SendDialog(rec, SessionStore.isDemo(ctx, id), onClose = { sending = false })

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this day?") },
            text = { Text("The recording is removed from the phone for good.") },
            confirmButton = {
                TextButton(onClick = { SessionStore.delete(ctx, id); confirmDelete = false; onDeleted() }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

internal fun difficultyColor(d: String): Color = when (d.lowercase()) {
    "novice", "easy" -> Color(0xFF43A047)
    "intermediate" -> Color(0xFF1E88E5)
    "advanced" -> Color(0xFFE0E0E0) // black diamond; light so it shows on the dark theme
    "expert", "extreme" -> Color(0xFFFF5252)
    "freeride" -> Color(0xFFFFA726)
    else -> Color.Gray
}
