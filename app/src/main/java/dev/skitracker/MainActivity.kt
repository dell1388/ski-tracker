package dev.skitracker

import android.Manifest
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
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
import dev.skitracker.core.Cue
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
    var showSeason by remember { mutableStateOf(false) }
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
            showSeason -> {
                BackHandler { showSeason = false }
                SeasonScreen(units, onBack = { showSeason = false }, onOpenDay = { showSeason = false; openId = it })
            }
            else -> HomeScreen(units, listVersion, onStart = ::start, onOpen = { openId = it }, onSeason = { showSeason = true })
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
        Text("Now: ${LiveLabels.of(live.liveState)}", fontSize = 22.sp, fontWeight = FontWeight.Bold)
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
            "$gpsText · barometer ${if (live.hasBarometer) "yes" else "no"} · accelerometer ${if (live.hasAccelerometer) "yes" else "no"}" +
                if (live.rawLogging) " · raw log on" else "",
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
private fun HomeScreen(units: Units, version: Int, onStart: () -> Unit, onOpen: (String) -> Unit, onSeason: () -> Unit) {
    val ctx = LocalContext.current
    val sessions by produceState<List<Pair<String, SessionSummary>>?>(null, version) {
        value = withContext(Dispatchers.IO) { SessionStore.list(ctx).map { it to SessionStore.load(ctx, it) } }
    }

    Button(onClick = onStart, modifier = Modifier.fillMaxWidth().height(64.dp)) {
        Text("Start ski day", fontSize = 20.sp)
    }
    SoundCard()
    Spacer(Modifier.height(8.dp))
    var raw by remember { mutableStateOf(Settings.rawLog(ctx)) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Raw sensor log")
            Text("Full-rate accelerometer, gyro, barometer, GPS. About 20–40 MB a day.", color = Color.Gray, fontSize = 12.sp)
        }
        Switch(checked = raw, onCheckedChange = { raw = it; Settings.setRawLog(ctx, it) })
    }
    Spacer(Modifier.height(8.dp))
    if (!sessions.isNullOrEmpty()) {
        OutlinedButton(onClick = onSeason, modifier = Modifier.fillMaxWidth()) { Text("Season stats") }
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

@Composable
internal fun StatGrid(stats: List<Pair<String, String>>) {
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

/** Sound cue setting (tones / voice / off) and a tap-to-hear preview of each cue. */
@Composable
private fun SoundCard() {
    val ctx = LocalContext.current
    val player = remember { CuePlayer(ctx) }
    DisposableEffect(Unit) { onDispose { player.release() } }
    var mode by remember { mutableStateOf(Settings.audio(ctx)) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Sound cues", modifier = Modifier.weight(1f))
                listOf(AudioMode.TONES to "Tones", AudioMode.VOICE to "Voice", AudioMode.OFF to "Off").forEach { (m, label) ->
                    FilterChip(
                        selected = mode == m,
                        onClick = { mode = m; Settings.setAudio(ctx, m); if (m == AudioMode.VOICE) player.prepareVoice() },
                        label = { Text(label) },
                    )
                }
            }
            if (mode != AudioMode.OFF) {
                Text("Tap to hear:", color = Color.Gray, fontSize = 12.sp)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(Cue.entries.toList()) { c ->
                        AssistChip(onClick = { player.play(listOf(c), mode) }, label = { Text(c.spoken) })
                    }
                }
            }
        }
    }
}
