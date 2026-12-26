package dev.skitracker

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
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
import dev.skitracker.core.Badge
import dev.skitracker.core.Conditions
import dev.skitracker.core.DayRecord
import dev.skitracker.core.Leg
import dev.skitracker.core.SafeFile
import dev.skitracker.core.Segment
import dev.skitracker.core.Segments
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.Weather
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

// ---- conditions ---------------------------------------------------------------------------

/**
 * Snow and weather for a day: nearest NWS station (sky, temperature, wind; last 7 days only),
 * nearest SNOTEL station (snow depth, new snow, temperature), and the Open-Meteo model only
 * for what the stations didn't have. Fetched once and kept as conditions.txt.
 */
object ConditionsRepo {
    private const val FILE = "conditions.txt"
    private fun file(ctx: Context, id: String) = File(SessionStore.dir(ctx, id), FILE)

    /** Cached conditions; ones saved before station data existed don't count, so they're fetched again. */
    fun cached(ctx: Context, id: String): Conditions? =
        file(ctx, id).takeIf { it.exists() }?.let { Weather.read(it.readText()) }?.takeIf { it.weatherSource != null || it.snowSource != null }

    /** True if the weather was saved before [ms]: the day went on after that. */
    fun olderThan(ctx: Context, id: String, ms: Long): Boolean = file(ctx, id).lastModified() < ms

    private fun get(url: String): String {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 30_000
            setRequestProperty("User-Agent", "Frostbyte/0.14 (Android ski log)")
            setRequestProperty("Accept", "application/geo+json, application/json")
        }
        try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode} from ${URL(url).host}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    private fun snotelStations(ctx: Context): List<dev.skitracker.core.Station> {
        val f = File(ctx.filesDir, "snotel-stations.json")
        if (!f.exists() || System.currentTimeMillis() - f.lastModified() > 30L * 86_400_000) {
            runCatching { get(dev.skitracker.core.Snotel.STATIONS_URL) }.onSuccess { f.writeText(it) }
        }
        return if (f.exists()) dev.skitracker.core.Snotel.stations(f.readText()) else emptyList()
    }

    /** Blocking; run off the main thread. */
    fun fetch(ctx: Context, id: String, s: SessionSummary): Result<Conditions> = runCatching {
        val p = s.track.getOrNull(s.track.size / 2) ?: error("No GPS track")
        val zone = SessionStore.zoneOrHere(ctx, id)
        val day = java.time.Instant.ofEpochMilli(s.startMs).atZone(zone).toLocalDate()
        val age = java.time.temporal.ChronoUnit.DAYS.between(day, java.time.LocalDate.now(zone))
        val model = runCatching { Weather.parse(get(Weather.url(p.lat, p.lon, s.startMs, zone = zone))) }.getOrNull()
        val nws = if (age > dev.skitracker.core.Nws.KEEP_DAYS) null else runCatching {
            val list = dev.skitracker.core.Nws.stations(get(dev.skitracker.core.Nws.stationsUrl(get(dev.skitracker.core.Nws.pointUrl(p.lat, p.lon)))!!))
            val st = list.firstOrNull { it.distanceKm(p.lat, p.lon) <= 40 }!!
            st to dev.skitracker.core.Nws.summarize(get(dev.skitracker.core.Nws.observationsUrl(st.id, s.track.first().tMs, s.track.last().tMs)))!!
        }.getOrNull()
        val snotel = runCatching {
            val st = dev.skitracker.core.Snotel.nearest(snotelStations(ctx), p.lat, p.lon)!!
            st to dev.skitracker.core.Snotel.reading(get(dev.skitracker.core.Snotel.dataUrl(st.id, day.toString(), day.minusDays(1).toString())), day.toString(), day.minusDays(1).toString())!!
        }.getOrNull()
        val cond = dev.skitracker.core.Combine.of(day.toString(), nws, snotel, model, p.lat, p.lon) ?: error("No weather for that day")
        file(ctx, id).writeText(Weather.format(cond))
        cond
    }
}

@Composable
internal fun ConditionsCard(c: Conditions?, failed: String?, units: Units, onRetry: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("Conditions", fontWeight = FontWeight.SemiBold)
            when {
                c != null -> {
                    fun temp(v: Double?) = v?.let { if (units.imperial) "${(it * 9 / 5 + 32).roundToInt()}°F" else "${it.roundToInt()}°C" } ?: "–"
                    fun snow(cm: Double?) = cm?.let { if (units.imperial) "%.1f in".format(it / 2.54) else "${it.roundToInt()} cm" } ?: "–"
                    fun wind(k: Double?) = k?.let { if (units.imperial) "${(it / 1.609).roundToInt()} mph" else "${it.roundToInt()} km/h" } ?: "–"
                    Text("${c.sky} · ${temp(c.tempMinC)} to ${temp(c.tempMaxC)} · wind up to ${wind(c.windMaxKmh)}", fontSize = 14.sp)
                    Text("New snow ${snow(c.newSnowCm)} · snow depth ${snow(c.snowDepthCm)}", fontSize = 14.sp)
                    c.weatherSource?.let { Text("Weather: $it", color = Palette.muted, fontSize = 12.sp) }
                    c.snowSource?.let { Text("Snow: $it", color = Palette.muted, fontSize = 12.sp) }
                }
                failed != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Couldn't get the weather: $failed", color = Color.Gray, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = onRetry) { Text("Retry") }
                }
                else -> Text("Getting the weather…", color = Color.Gray, fontSize = 14.sp)
            }
        }
    }
}

// ---- segments -----------------------------------------------------------------------------

/** Your segments, in files/segments.txt. */
object SegmentStore {
    private fun file(ctx: Context) = File(ctx.filesDir, "segments.txt")
    fun all(ctx: Context): List<Segment> = file(ctx).takeIf { it.exists() }?.let { Segments.parse(it.readText()) } ?: emptyList()
    /** False if the phone was too full to save it; the others are kept either way. */
    fun add(ctx: Context, s: Segment): Boolean = save(ctx, all(ctx) + s)
    fun remove(ctx: Context, id: String): Boolean = save(ctx, all(ctx).filter { it.id != id })
    private fun save(ctx: Context, l: List<Segment>) = runCatching { SafeFile.write(file(ctx), Segments.format(l)) }.isSuccess
}

/** On a run: pick part of it and save it as a segment to time yourself on. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MakeSegment(s: SessionSummary, leg: Leg, defaultName: String, units: Units) {
    val ctx = LocalContext.current
    val pts = remember(s, leg) { s.track.filter { it.tMs in leg.startMs..leg.endMs } }
    if (pts.size < 10) return
    var open by remember(leg) { mutableStateOf(false) }
    var range by remember(leg) { mutableStateOf(0f..1f) }
    var name by remember(leg) { mutableStateOf(defaultName) }
    var saved by remember(leg) { mutableStateOf<String?>(null) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!open) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(saved ?: "Time yourself on part of this run", color = Palette.muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { open = true; saved = null }) { Text("Make a segment") }
                }
                return@Column
            }
            val a = (range.start * (pts.size - 1)).toInt(); val b = (range.endInclusive * (pts.size - 1)).toInt()
            val part = pts.subList(a, maxOf(a + 1, b) + 1)
            Text("${units.alt(part.first().altM - part.last().altM)} down · ${Units.duration((part.last().tMs - part.first().tMs) / 1000.0)} this time", fontWeight = FontWeight.SemiBold)
            RangeSlider(value = range, onValueChange = { range = it })
            OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = name.isNotBlank() && part.size >= 5, onClick = {
                    val g = Segments.fromTrack(System.currentTimeMillis().toString(), name.trim(), part)
                    if (g != null && !SegmentStore.add(ctx, g)) { sayFailed(ctx, "Couldn't save the segment"); return@Button }
                    open = false; saved = "Saved “${name.trim()}”. See Season → Segments."
                }) { Text("Save segment") }
                TextButton(onClick = { open = false }) { Text("Cancel") }
            }
        }
    }
}

/** Each segment with your quickest times across every recorded day. */
@Composable
internal fun SegmentBoards(days: List<DayRecord>, units: Units, onOpenDay: (String) -> Unit) {
    val ctx = LocalContext.current
    var version by remember { mutableStateOf(0) }
    val segs = remember(version) { SegmentStore.all(ctx) }
    if (segs.isEmpty()) {
        Text("No segments yet. Open a run and tap Make a segment.", color = Color.Gray, fontSize = 14.sp)
        return
    }
    // Reads every day's track, one after the other.
    val boards by produceState<Map<String, List<dev.skitracker.core.Effort>>?>(null, segs, days) {
        value = withContext(Dispatchers.IO) { Segments.leaderboards(segs, days) }
    }
    for (seg in segs) {
        val board = boards?.let { it[seg.id].orEmpty() }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(seg.name + (board?.let { " · ${it.size}×" } ?: ""), fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    TextButton(onClick = { SegmentStore.remove(ctx, seg.id); version++ }) { Text("Delete") }
                }
                if (board == null) { Text("Timing your runs…", color = Color.Gray, fontSize = 14.sp); return@Column }
                if (board.isEmpty()) Text("No times yet", color = Color.Gray, fontSize = 14.sp)
                board.take(5).forEachIndexed { i, e ->
                    Text(
                        "${i + 1}. ${Units.duration(e.durationS)} · ${SessionStore.shortDay(e.startMs, e.zone)} ${SessionStore.clock(e.startMs, e.zone)} · top ${units.speed(e.topSpeedMps)}" +
                            if (i == 0 && board.size > 1) "  ★ best" else "",
                        fontSize = 14.sp,
                        modifier = Modifier.padding(top = 2.dp).clickable { onOpenDay(e.dayId) },
                    )
                }
            }
        }
    }
}

// ---- badges -------------------------------------------------------------------------------

@Composable
internal fun BadgeList(badges: List<Badge>) {
    val earned = badges.count { it.earnedMs != null }
    Text("$earned of ${badges.size} earned", color = Palette.muted, fontSize = 13.sp)
    for (b in badges) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (b.earnedMs != null) "★ " else "☆ ", color = if (b.earnedMs != null) Palette.warn else Palette.muted)
                    Text(b.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    b.earnedMs?.let { Text(SessionStore.shortDay(it, b.zone), color = Palette.muted, fontSize = 13.sp) }
                }
                Text(b.detail, color = Color.Gray, fontSize = 14.sp)
                if (b.earnedMs == null && b.progress > 0) {
                    LinearProgressIndicator(progress = { b.progress.toFloat() }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                }
            }
        }
    }
}
