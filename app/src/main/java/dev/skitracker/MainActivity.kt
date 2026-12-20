package dev.skitracker

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.skitracker.core.LegType
import dev.skitracker.core.SessionSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF4FC3F7), background = Color(0xFF0B1A2A), surface = Color(0xFF0B1A2A))) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    App()
                }
            }
        }
    }
}

@Composable
private fun App() {
    val ctx = LocalContext.current
    val live by TrackingState.state.collectAsStateWithLifecycle()
    var units by remember { mutableStateOf(Units.fromPrefs(ctx)) }
    var openId by remember { mutableStateOf<String?>(null) }
    var listVersion by remember { mutableStateOf(0) }

    val permissions = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.ACCESS_FINE_LOCATION] == true) TrackingService.start(ctx)
    }

    fun start() {
        val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) TrackingService.start(ctx) else launcher.launch(permissions)
    }

    // Refresh the list when a recording ends.
    LaunchedEffect(live.recording) { if (!live.recording) listVersion++ }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Ski Tracker", fontSize = 26.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = { units = Units(!units.imperial).also { Units.save(ctx, it.imperial) } }) {
                Text(if (units.imperial) "ft · mph" else "m · km/h")
            }
        }
        Spacer(Modifier.height(12.dp))

        val id = openId
        when {
            live.recording -> LiveScreen(live, units, onStop = { TrackingService.stop(ctx) })
            id != null -> {
                BackHandler { openId = null }
                DetailScreen(id, units, onBack = { openId = null }, onDeleted = { openId = null; listVersion++ })
            }
            else -> HomeScreen(units, listVersion, onStart = ::start, onOpen = { openId = it })
        }
    }
}

// ---- live --------------------------------------------------------------------------------

@Composable
private fun LiveScreen(live: LiveState, units: Units, onStop: () -> Unit) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    val s = live.summary

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Recording · ${Units.duration((now - live.startMs) / 1000.0)}", color = Color(0xFFFF8A80), fontWeight = FontWeight.SemiBold)
        StatGrid(
            listOf(
                "Speed" to units.speed(live.currentSpeedMps),
                "Altitude" to units.alt(live.currentAltM),
                "Runs" to "${s?.runCount ?: 0}",
                "Vertical" to units.alt(s?.totalVerticalM ?: 0.0),
                "Top speed" to units.speed(s?.topSpeedMps ?: 0.0),
                "Distance" to units.dist(s?.runDistanceM ?: 0.0),
                "Lifts" to "${s?.liftCount ?: 0}",
                "Jumps" to "${s?.jumpCount ?: 0}",
            ),
        )
        val gpsText = when {
            live.gpsFixes == 0 -> "Waiting for GPS…"
            else -> "GPS ±${live.lastAccuracyM.toInt()} m · ${live.gpsFixes} fixes"
        }
        Text(
            "$gpsText · barometer ${if (live.hasBarometer) "yes" else "no"} · accelerometer ${if (live.hasAccelerometer) "yes" else "no"}",
            color = Color.Gray, fontSize = 13.sp,
        )
        Text("Stats update every 10 s. Runs count once you've dropped 25 m (82 ft).", color = Color.Gray, fontSize = 13.sp)
        Button(
            onClick = onStop,
            modifier = Modifier.fillMaxWidth().height(56.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
        ) { Text("Stop", fontSize = 18.sp) }
    }
}

// ---- home --------------------------------------------------------------------------------

@Composable
private fun HomeScreen(units: Units, version: Int, onStart: () -> Unit, onOpen: (String) -> Unit) {
    val ctx = LocalContext.current
    val sessions by produceState<List<Pair<String, SessionSummary>>?>(null, version) {
        value = withContext(Dispatchers.IO) { SessionStore.list(ctx).map { it to SessionStore.load(ctx, it) } }
    }

    Button(onClick = onStart, modifier = Modifier.fillMaxWidth().height(64.dp)) {
        Text("Start ski day", fontSize = 20.sp)
    }
    Spacer(Modifier.height(16.dp))
    val list = sessions
    when {
        list == null -> Text("Loading…", color = Color.Gray)
        list.isEmpty() -> Text(
            "No days yet. Start recording at the base; keep the phone in a pocket. Screen can be off.",
            color = Color.Gray,
        )
        else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(list, key = { it.first }) { (id, s) ->
                Card(Modifier.fillMaxWidth().clickable { onOpen(id) }) {
                    Column(Modifier.padding(14.dp)) {
                        Text(SessionStore.title(s.startMs), fontWeight = FontWeight.SemiBold)
                        Text(
                            "${s.runCount} runs · ${units.alt(s.totalVerticalM)} · top ${units.speed(s.topSpeedMps)} · ${Units.duration(s.totalTimeS)}",
                            color = Color.Gray, fontSize = 14.sp,
                        )
                    }
                }
            }
        }
    }
}

// ---- detail ------------------------------------------------------------------------------

@Composable
private fun DetailScreen(id: String, units: Units, onBack: () -> Unit, onDeleted: () -> Unit) {
    val ctx = LocalContext.current
    val summary by produceState<SessionSummary?>(null, id) {
        value = withContext(Dispatchers.IO) { SessionStore.load(ctx, id) }
    }
    var confirmDelete by remember { mutableStateOf(false) }

    val s = summary ?: run { Text("Loading…", color = Color.Gray); return }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("← Back") }
                Text(SessionStore.title(s.startMs), fontWeight = FontWeight.SemiBold)
            }
        }
        item {
            StatGrid(
                listOf(
                    "Runs" to "${s.runCount}",
                    "Vertical" to units.alt(s.totalVerticalM),
                    "Top speed" to units.speed(s.topSpeedMps),
                    "Avg speed" to units.speed(s.avgRunSpeedMps),
                    "Distance" to units.dist(s.runDistanceM),
                    "Lifts" to "${s.liftCount}",
                    "On runs" to Units.duration(s.runTimeS),
                    "On lifts" to Units.duration(s.liftTimeS),
                    "Peak" to units.alt(s.maxAltM),
                    "Base" to units.alt(s.minAltM),
                    "Jumps" to "${s.jumpCount}",
                    "Best air" to if (s.jumpCount > 0) String.format("%.2f s", s.longestAirS) else "–",
                ),
            )
        }
        item {
            Text(
                "Altitude from ${if (s.altitudeSource.name == "BAROMETER") "barometer + GPS" else "GPS only"} · total ${Units.duration(s.totalTimeS)}",
                color = Color.Gray, fontSize = 13.sp,
            )
        }
        var runNo = 0
        val legs = s.legs.map { leg -> if (leg.type == LegType.RUN) ++runNo to leg else 0 to leg }
        items(legs) { (n, leg) ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    when (leg.type) {
                        LegType.RUN -> {
                            Text("Run $n", fontWeight = FontWeight.SemiBold)
                            Text(
                                "${units.alt(leg.verticalM)} down · ${units.dist(leg.distanceM)} · ${Units.duration(leg.durationS)}",
                                fontSize = 14.sp,
                            )
                            Text(
                                "top ${units.speed(leg.maxSpeedMps)} · avg ${units.speed(leg.avgSpeedMps)}" +
                                    if (leg.jumps.isNotEmpty()) " · ${leg.jumps.size} jumps, best ${String.format("%.2f s", leg.jumps.maxOf { it.airtimeS })}" else "",
                                color = Color.Gray, fontSize = 14.sp,
                            )
                        }
                        else -> Text(
                            "${if (leg.type == LegType.LIFT) "Lift" else "Climb"} · ${units.alt(leg.verticalM)} up · ${Units.duration(leg.durationS)}",
                            color = Color.Gray, fontSize = 14.sp,
                        )
                    }
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = {
                    val uri = SessionStore.exportGpx(ctx, s)
                    val send = Intent(Intent.ACTION_SEND)
                        .setType("application/gpx+xml")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    ctx.startActivity(Intent.createChooser(send, "Export GPX"))
                }) { Text("Export GPX") }
                OutlinedButton(onClick = { confirmDelete = true }) { Text("Delete") }
            }
        }
    }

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

@Composable
private fun StatGrid(stats: List<Pair<String, String>>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        stats.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { (label, value) ->
                    Card(Modifier.weight(1f)) {
                        Column(Modifier.padding(12.dp)) {
                            Text(label, color = Color.Gray, fontSize = 13.sp)
                            Text(value, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}
