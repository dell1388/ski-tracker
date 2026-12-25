package dev.skitracker

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.ResortHit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.log2

/** On the Record tab: what's saved, and the way in. */
@Composable
internal fun ResortCard(onOpen: () -> Unit) {
    val ctx = LocalContext.current
    val saved by ResortStore.saved.collectAsState()
    val job by ResortStore.job.collectAsState()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { ResortStore.all(ctx) } }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 14.dp, top = 6.dp, bottom = 6.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val list = saved.orEmpty()
                Text(if (list.isEmpty()) "Preload a resort" else "Works without signal", fontWeight = FontWeight.SemiBold)
                Text(
                    job?.takeIf { it.running }?.let { "Saving ${it.name}…" }
                        ?: list.joinToString { it.resort.name + if (it.complete) "" else " (map unfinished)" }.ifEmpty { "Lifts, trails and map on the phone, for days without signal." },
                    color = Palette.muted, fontSize = 13.sp,
                )
            }
            TextButton(onClick = onOpen) { Text(if (saved.isNullOrEmpty()) "Choose" else "Resorts") }
        }
    }
}

@Composable
internal fun ResortScreen(units: Units, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val saved by ResortStore.saved.collectAsState()
    val job by ResortStore.job.collectAsState()
    var text by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var hits by remember { mutableStateOf<List<ResortHit>?>(null) }
    var failed by remember { mutableStateOf<String?>(null) }
    var open by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { ResortStore.all(ctx) } }

    fun search() {
        if (searching || text.trim().length < 3) return
        focus.clearFocus()
        searching = true; hits = null; failed = null
        ResortStore.clearError()
        scope.launch {
            ResortStore.search(ctx, text).onSuccess { hits = it }.onFailure { failed = ResortStore.reason(it) }
            searching = false
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← Back") }
            Text("Preload a resort", fontWeight = FontWeight.SemiBold)
        }
        Text("Do this on wifi. Lift lines, trail names and the map then work there without signal. Weather still needs it.", color = Palette.muted, fontSize = 13.sp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = text, onValueChange = { text = it }, label = { Text("Resort or town") }, singleLine = true, modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { search() }),
            )
            Button(onClick = { search() }, enabled = !searching && text.trim().length >= 3) { Text(if (searching) "…" else "Search") }
        }
        failed?.let { Text("Search failed: $it", color = Palette.warn, fontSize = 14.sp) }
        if (searching) Text("Searching…", color = Palette.muted, fontSize = 14.sp)
        hits?.let { list ->
            if (list.isEmpty()) Text("Nothing found. Try the nearest town.", color = Palette.muted, fontSize = 14.sp)
            for (h in list.take(8)) Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(start = 14.dp, top = 4.dp, bottom = 4.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(h.name, fontWeight = FontWeight.SemiBold)
                        val away = remember(h) { ResortStore.distanceTo(ctx, h) }
                        Text(
                            listOfNotNull(if (h.skiArea) "Ski area" else "Resort near here", h.where, away?.let { units.dist(it) + " away" }).joinToString(" · "),
                            color = Palette.muted, fontSize = 12.sp,
                        )
                    }
                    TextButton(enabled = job?.running != true, onClick = { hits = null; text = ""; ResortStore.save(ctx, h) }) { Text("Save") }
                }
            }
        }
        job?.let { j ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(j.name, fontWeight = FontWeight.SemiBold)
                    if (j.error != null) {
                        Text("Not saved: ${j.error}.".takeIf { j.retry != null } ?: "${j.error}.", color = Palette.warn, fontSize = 14.sp)
                        j.retry?.let { h -> Button(onClick = { ResortStore.save(ctx, h) }) { Text("Try again") } }
                    }
                    else {
                        Text(j.step + if (j.total > 0) " ${j.done} of ${j.total}" else "", color = Palette.muted, fontSize = 14.sp)
                        if (j.total > 0) LinearProgressIndicator(progress = { j.done.toFloat() / j.total }, modifier = Modifier.fillMaxWidth())
                        else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text("Keep Frostbyte open until it's done.", color = Palette.muted, fontSize = 12.sp)
                    }
                }
            }
        }
        for (s in saved.orEmpty()) Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val r = s.resort
                val busy = job?.running == true
                Text(r.name, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                Text("${r.liftCount} lifts · ${r.trailCount} trails · saved ${SessionStore.shortDay(r.savedMs)}", fontSize = 14.sp)
                if (s.complete) Text("✓ Ready without signal · ${String.format("%.1f MB", s.bytes / 1e6)}", color = Palette.good, fontSize = 14.sp)
                else if (!busy) Text("Lifts and trails ready. Map ${s.tilesDone * 100 / r.tiles.size.coerceAtLeast(1)}% saved.", color = Palette.warn, fontSize = 14.sp)
                Row {
                    if (!s.complete) TextButton(enabled = !busy, onClick = { ResortStore.finish(ctx, s) }) { Text("Finish map") }
                    TextButton(onClick = { open = if (open == s.file.name) null else s.file.name }) { Text(if (open == s.file.name) "Hide map" else "See map") }
                    TextButton(enabled = !busy, onClick = { ResortStore.save(ctx, ResortHit(r.name, null, r.lat, r.lon, true)) }) { Text("Update") }
                    TextButton(enabled = !busy, onClick = { scope.launch(Dispatchers.IO) { ResortStore.remove(ctx, s) } }) { Text("Remove") }
                }
                if (open == s.file.name) ResortMap(s)
            }
        }
        Text("© OpenStreetMap contributors · Mapzen terrain", color = Palette.muted, fontSize = 11.sp)
    }
}

/** The saved map by itself: what you'll have without signal. */
@Composable
private fun ResortMap(s: SavedResort) {
    val ctx = LocalContext.current
    val tileVersion by Tiles.version.collectAsState()
    val b = remember(s) { s.resort.pistes.let { p -> doubleArrayOf(p.minOf { it.lats.min() }, p.maxOf { it.lats.max() }, p.minOf { it.lons.min() }, p.maxOf { it.lons.max() }) } }
    val fitC = (b[0] + b[1]) / 2 to (b[2] + b[3]) / 2
    var zoomDelta by remember(s.file) { mutableStateOf(0.0) }
    var center by remember(s.file) { mutableStateOf<Pair<Double, Double>?>(null) }
    val fit = remember { DoubleArray(1) }
    Canvas(
        Modifier.fillMaxWidth().aspectRatio(1f).clipToBounds().mapGestures(
            s.file,
            onTransform = { zc, pan ->
                val eff = fit[0] + zoomDelta
                val c = center ?: fitC
                center = Mercator.lat(Mercator.y(c.first, eff) - pan.y, eff) to Mercator.lon(Mercator.x(c.second, eff) - pan.x, eff)
                if (zc > 0f) zoomDelta = (zoomDelta + log2(zc.toDouble())).coerceIn(-1.0, 5.0)
            },
            onReset = { zoomDelta = 0.0; center = null },
        ),
    ) {
        tileVersion // redraw when tiles arrive
        fit[0] = fitZoom(b[0], b[1], b[2], b[3], size.width.toDouble(), size.height.toDouble(), 10.dp.toPx().toDouble())
        drawTiles(ctx, center ?: fitC, fit[0] + zoomDelta, offline = true)
    }
    SlopeKey()
}
