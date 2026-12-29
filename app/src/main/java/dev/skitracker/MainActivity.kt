package dev.skitracker

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.skitracker.core.Cue
import dev.skitracker.core.DayRecord
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.TurnStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        BuildInfo.VERSION = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
        Cloud.refresh(this)
        applicationContext.let { Thread({ RawCopy.rescan(it); PisteRepo.prefetchLifts(it) }, "ski-open").start() }
        handleSignIn(intent)
        // Not again when Android brings the page back by itself, or from the list of recent apps.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) handleFile(intent)
        setContent { SkiTheme { App() } }
    }

    /** Back in front: a recording that was cut off goes on. */
    override fun onStart() {
        super.onStart()
        Recovery.check(applicationContext, visible = true)
    }

    /** Turning the phone or switching dark mode only redraws the page (see the manifest). */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        enableEdgeToEdge()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSignIn(intent)
        handleFile(intent)
    }

    /** A friend's day opened from, or shared by, another app. Read and shown first, kept only on a tap. */
    private fun handleFile(intent: Intent) {
        val uri = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.takeIf { !Cloud.isRedirect(it) && it.scheme != "dev.skitracker" }
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, android.net.Uri::class.java)
            else -> null
        } ?: return
        FriendStore.asked.value = uri
    }

    private fun handleSignIn(intent: Intent?) {
        val uri = intent?.data
        if (!Cloud.isRedirect(uri)) return
        val app = applicationContext
        Thread({ Cloud.finishSignIn(app, uri!!) }, "ski-signin").start()
    }
}

private enum class Tab(val label: String) { RECORD("Record"), DAYS("Days"), SEASON("Season"), SETTINGS("Settings") }

@Composable
private fun App() {
    val ctx = LocalContext.current
    val live by TrackingState.state.collectAsStateWithLifecycle()
    var units by remember { mutableStateOf(Units.fromPrefs(ctx)) }
    var tab by rememberSaveable { mutableStateOf(Tab.RECORD) }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    var openRunNo by rememberSaveable { mutableStateOf<Int?>(null) }
    var editId by rememberSaveable { mutableStateOf<String?>(null) }
    // Where you were on the day's screen, for coming back from the editor.
    val screens = rememberSaveableStateHolder()
    // Season run list choices survive opening a day from it.
    val seasonRuns = remember { SeasonRunsState() }
    var listVersion by remember { mutableIntStateOf(0) }

    val cloud by Cloud.status.collectAsStateWithLifecycle()
    val dataVersion by DataEvents.version.collectAsStateWithLifecycle()
    // Refresh lists when a recording ends, a sync restores days, or demo days change.
    LaunchedEffect(live.recording, cloud.lastSyncMs, dataVersion) { if (!live.recording) listVersion++ }

    // The two days on the compare page; one of them empty means it still has to be picked.
    var comparing by rememberSaveable { mutableStateOf(false) }
    var first by rememberSaveable { mutableStateOf<String?>(null) }
    var second by rememberSaveable { mutableStateOf<String?>(null) }
    var friendsTab by rememberSaveable { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    fun compare(a: String?, b: String?) { first = a; second = b; comparing = true }
    fun compareWith(f: dev.skitracker.core.FriendDay) {
        scope.launch { compare(withContext(Dispatchers.IO) { DayRef.matching(ctx, f) }, DayRef.friend(f.day.id)) }
    }
    val asked by FriendStore.asked.collectAsStateWithLifecycle()
    asked?.let { uri ->
        OpenFileDialog(uri, units, onClose = { FriendStore.asked.value = null }, onKept = { f ->
            FriendStore.asked.value = null
            editId = null; openId = null; openRunNo = null; tab = Tab.DAYS; friendsTab = true; listVersion++
            compareWith(f)
        })
    }

    editId?.let { id ->
        // The whole screen, without the tabs.
        EditScreen(id, units, onDone = { editId = null; openRunNo = null; listVersion++ })
        return
    }

    screens.SaveableStateProvider("main") { Scaffold(
        containerColor = Palette.bg,
        bottomBar = {
            NavigationBar(containerColor = Palette.panel) {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t; openId = null; openRunNo = null; comparing = false },
                        icon = {
                            Icon(
                                when (t) {
                                    Tab.RECORD -> Icons.Filled.PlayArrow
                                    Tab.DAYS -> Icons.Filled.List
                                    Tab.SEASON -> Icons.Filled.DateRange
                                    Tab.SETTINGS -> Icons.Filled.Settings
                                },
                                contentDescription = t.label,
                            )
                        },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { inner ->
        Box(Modifier.fillMaxSize().padding(inner).padding(horizontal = 16.dp, vertical = 12.dp)) {
            val id = openId
            when {
                comparing -> CompareScreen(first, second, units, onPick = { a, ref -> if (a) first = ref else second = ref }, onBack = { comparing = false })
                id != null -> {
                    BackHandler { openId = null }
                    DetailScreen(id, units, onBack = { openId = null; openRunNo = null }, onDeleted = { openId = null; openRunNo = null; listVersion++ }, initialRun = openRunNo, onEdit = { editId = id }, onCompare = { compare(DayRef.own(id), null) })
                }
                tab == Tab.RECORD -> if (live.recording) LiveScreen(live, units) else RecordTab(units, listVersion, onOpen = { openId = it })
                tab == Tab.DAYS -> Column {
                    DaysTab(units, listVersion, friendsTab, onFriends = { friendsTab = it }, onOpen = { openId = it }, onOpenFile = { FriendStore.asked.value = it }, onFriend = { compareWith(it) })
                }
                tab == Tab.SEASON -> Column { SeasonScreen(units, onBack = null, onOpenDay = { openId = it }, runs = seasonRuns, onOpenRun = { d, n -> openRunNo = n; openId = d }) }
                tab == Tab.SETTINGS -> SettingsTab(units, onUnits = { units = it })
            }
        }
    } }
}

// ---- record ------------------------------------------------------------------------------

@Composable
private fun RecordTab(units: Units, version: Int, onOpen: (String) -> Unit) {
    val ctx = LocalContext.current
    val setup = rememberSetupStatus()
    var askSetup by remember { mutableStateOf(false) }
    val lastDay by produceState<DayRecord?>(null, version) {
        value = withContext(Dispatchers.IO) { SessionStore.list(ctx).firstOrNull()?.let { SessionStore.record(ctx, it) } }
    }
    val live by TrackingState.state.collectAsStateWithLifecycle()
    var cut by remember { mutableStateOf(Recovery.cut(ctx)) }
    LifecycleResumeEffect(version) { cut = Recovery.cut(ctx); onPauseOrDispose { } }
    var noRoom by remember { mutableStateOf(false) }
    val today by produceState(false, version) { value = withContext(Dispatchers.IO) { SessionStore.dayFor(ctx, System.currentTimeMillis()) != null } }
    var resorts by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.ACCESS_FINE_LOCATION] == true) TrackingService.start(ctx)
    }

    fun start(force: Boolean) {
        val now = SetupStatus.read(ctx)
        when {
            !TrackingService.hasRoom(ctx) -> noRoom = true
            !now.canRecord -> askLocation.launch(
                buildList {
                    add(Manifest.permission.ACCESS_FINE_LOCATION)
                    add(Manifest.permission.ACCESS_COARSE_LOCATION)
                    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                }.toTypedArray(),
            )
            !now.complete && !force -> askSetup = true
            else -> TrackingService.start(ctx)
        }
    }

    if (resorts) {
        BackHandler { resorts = false }
        ResortScreen(units, onBack = { resorts = false })
        return
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Frostbyte", fontSize = 28.sp, fontWeight = FontWeight.Bold)
        if (live.unsaved) Notice("Today isn't all saved yet", "The phone is full. Free up some space and the rest saves itself. Don't close Frostbyte before that.")
        cut?.let { c ->
            Notice("Recording stopped at ${SessionStore.clock(c.lastMs)}", "The app was closed while recording. What it had is saved.") {
                Button(onClick = { cut = null; start(force = true) }) { Text("Go on recording") }
                TextButton(onClick = { Recovery.end(ctx); cut = null }) { Text("The day is done") }
            }
        }
        Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
            Button(
                onClick = { start(force = false) },
                shape = CircleShape,
                modifier = Modifier.size(180.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Palette.accent),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("START", fontSize = 28.sp, fontWeight = FontWeight.Black, color = Color(0xFF00283A))
                    Text(if (today) "adds to today" else "ski day", fontSize = 14.sp, color = Color(0xFF00283A))
                }
            }
        }
        Text(
            "Start at the base, phone in a pocket, screen off. You'll hear a cue each time the state changes.",
            color = Palette.muted, fontSize = 13.sp,
        )
        ResortCard(onOpen = { resorts = true })
        if (!setup.complete) SetupCard(setup)
        lastDay?.let { d ->
            Text("Last day", fontWeight = FontWeight.SemiBold)
            DayCard(d, units) { onOpen(d.id) }
        }
    }

    if (noRoom) {
        AlertDialog(
            onDismissRequest = { noRoom = false },
            title = { Text("The phone is full") },
            text = { Text("There's too little room left to record a day. Free up some space first, 200 MB or more.") },
            confirmButton = { TextButton(onClick = { noRoom = false }) { Text("OK") } },
        )
    }

    if (askSetup) {
        AlertDialog(
            onDismissRequest = { askSetup = false },
            title = { Text("Keep recording with the screen off?") },
            text = {
                Text(
                    "Some setup is missing, so Android may pause or stop the recording once the phone is locked. " +
                        "The checklist on this screen fixes it in a few taps.",
                )
            },
            confirmButton = { TextButton(onClick = { askSetup = false }) { Text("Set up first") } },
            dismissButton = { TextButton(onClick = { askSetup = false; start(force = true) }) { Text("Start anyway") } },
        )
    }
}

// ---- live --------------------------------------------------------------------------------

@Composable
private fun LiveScreen(live: LiveState, units: Units) {
    val ctx = LocalContext.current
    var confirmStop by remember { mutableStateOf(false) }
    val id = live.sessionId ?: return
    // Stats are kept fresh while this page is on screen, and brought up to date as it opens.
    LifecycleResumeEffect(id) {
        TrackingState.watch(true)
        onPauseOrDispose { TrackingState.watch(false) }
    }

    // Everything a finished day shows, for today so far. The header follows the live state by itself,
    // so the rest is only redrawn when the stats change.
    val header: @Composable () -> Unit = remember(id, units) { { LiveHeader(units, onStop = { confirmStop = true }) } }
    DetailScreen(id, units, onBack = {}, onDeleted = {}, live = live.summary ?: remember(id) { SessionSummary.empty(live.startMs) }, liveHeader = header)

    val ask = live.ask
    if (confirmStop && ask != null) {
        val at = SessionStore.clock(ask.sinceMs)
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("Stop recording?") },
            text = { Text("The skiing seems to have ended at $at. End the day there to leave out what came after, like the drive home. Edit segments can undo it.") },
            confirmButton = { TextButton(onClick = { confirmStop = false; TrackingService.stop(ctx, ask.sinceMs) }) { Text("End day at $at") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { confirmStop = false }) { Text("Cancel") }
                    TextButton(onClick = { confirmStop = false; TrackingService.stop(ctx) }) { Text("Keep it all") }
                }
            },
        )
    } else if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("Stop recording?") },
            text = { Text("The day is saved. Start again today and it goes on as the same day.") },
            confirmButton = { TextButton(onClick = { confirmStop = false; TrackingService.stop(ctx) }) { Text("Stop") } },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("Keep recording") } },
        )
    }
}

@Composable
private fun LiveHeader(units: Units, onStop: () -> Unit) {
    val ctx = LocalContext.current
    val live by TrackingState.state.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    val stateColor = Palette.state(live.liveState)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.foundation.Canvas(Modifier.size(10.dp)) { drawCircle(Palette.danger) }
            val since = live.summary?.startMs?.takeIf { it > 0 && it < live.startMs - 60_000 }
            Text(
                "  Recording · ${Units.duration((now - live.startMs) / 1000.0)}" + (since?.let { " · today since ${SessionStore.clock(it)}" } ?: ""),
                color = Palette.muted, fontWeight = FontWeight.SemiBold,
            )
        }
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = stateColor.copy(alpha = 0.22f))) {
            Column(Modifier.padding(16.dp)) {
                Text("Now", color = Palette.muted, fontSize = 13.sp)
                Text(LiveLabels.of(live.liveState), fontSize = 34.sp, fontWeight = FontWeight.Black, color = stateColor)
                Text(units.speed(live.currentSpeedMps) + " · " + units.alt(live.currentAltM), fontSize = 18.sp)
            }
        }
        when (live.gps) {
            GpsTrouble.LOCATION_OFF -> Notice("Location is off", "Your runs aren't being recorded.") {
                Button(onClick = { runCatching { ctx.startActivity(Alerts.locationSettings()) } }) { Text("Turn on") }
            }
            GpsTrouble.NO_GPS -> Notice("No GPS since ${SessionStore.clock(live.gpsLostMs)}", "Normal indoors. Outside, a pocket nearer the sky may help.")
            GpsTrouble.NONE -> Unit
        }
        when (live.storage) {
            Storage.FULL -> Notice("Phone is full", "The recording is only in memory now. Free up some space and it saves itself.")
            Storage.LOW -> Notice("Phone is nearly full", "Free up some space so the recording can go on.")
            Storage.OK -> Unit
        }
        if (live.motionLostMs > 0) Notice(
            "No turns since ${SessionStore.clock(live.motionLostMs)}",
            "The phone sends no motion readings. Runs are still recorded. If this stays, restarting the phone may help.",
        )
        live.ask?.let { a ->
            Notice("Still skiing?", if (a.why == dev.skitracker.core.ForgotStop.Why.DRIVING) "It looks like you're driving." else "Nothing has moved since ${SessionStore.clock(a.sinceMs)}.") {
                Button(onClick = { TrackingService.stop(ctx, a.sinceMs) }) { Text("End day at ${SessionStore.clock(a.sinceMs)}") }
                TextButton(onClick = { TrackingService.keepGoing(ctx) }) { Text("Keep going") }
            }
        }
        val gpsText = if (live.gps == GpsTrouble.LOCATION_OFF) "no GPS" else if (live.gpsFixes == 0) "Waiting for GPS…" else "GPS ±${live.lastAccuracyM.toInt()} m"
        Text(
            listOfNotNull(
                gpsText,
                if (live.hasBarometer) "barometer" else "no barometer",
                if (live.rawCopy) "raw log on, copy in Downloads" else if (live.rawLogging) "raw log on" else null,
                live.liftsMapped?.let { "$it lifts mapped" } ?: "no lift map yet",
                "sound: " + Settings.audio(ctx).name.lowercase(),
            ).joinToString(" · "),
            color = Palette.muted, fontSize = 13.sp,
        )
        Button(
            onClick = onStop,
            modifier = Modifier.fillMaxWidth().height(56.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Palette.danger),
        ) { Text("Stop", fontSize = 18.sp) }
        Text("Today · updates every 30 seconds", fontWeight = FontWeight.SemiBold)
    }
}

/** Something about the recording that needs the user. */
@Composable
private fun Notice(title: String, text: String, buttons: (@Composable () -> Unit)? = null) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Palette.warnPanel)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Text(text, fontSize = 14.sp)
            if (buttons != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
        }
    }
}

// ---- days --------------------------------------------------------------------------------

@Composable
private fun DaysTab(
    units: Units, version: Int, friends: Boolean, onFriends: (Boolean) -> Unit, onOpen: (String) -> Unit,
    onOpenFile: (android.net.Uri) -> Unit, onFriend: (dev.skitracker.core.FriendDay) -> Unit,
) {
    val ctx = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Days", fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        FilterChip(selected = !friends, onClick = { onFriends(false) }, label = { Text("Yours") })
        FilterChip(selected = friends, onClick = { onFriends(true) }, label = { Text("Friends") })
    }
    Spacer(Modifier.height(10.dp))
    if (friends) { FriendsList(units, version, onOpenFile, onFriend); return }
    // Newest first, each shown as soon as it's there.
    val sessions by produceState<List<DayRecord>?>(null, version) {
        withContext(Dispatchers.IO) {
            val old = value.orEmpty().associateBy { it.id }
            val ids = SessionStore.list(ctx)
            if (ids.isEmpty()) { value = emptyList(); return@withContext }
            val out = ArrayList<DayRecord>()
            for (id in ids) { ensureActive(); out += SessionStore.record(ctx, id); if (old.isEmpty()) value = out.toList() }
            value = out
        }
    }
    val list = sessions
    when {
        list == null -> Text("Loading…", color = Palette.muted)
        list.isEmpty() -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("No days yet. Start one from Record, or add demo days to try the charts.", color = Palette.muted)
            DemoCard()
        }
        else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(list, key = { it.id }) { d -> DayCard(d, units, SessionStore.isDemo(ctx, d.id)) { onOpen(d.id) } }
        }
    }
}

@Composable
internal fun DayCard(d: DayRecord, units: Units, demo: Boolean = false, onClick: () -> Unit) {
    val s = d.summary
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(SessionStore.title(s.startMs, d.zone) + if (demo) " · demo" else "", color = Palette.muted, fontSize = 13.sp)
            Row(verticalAlignment = Alignment.Bottom) {
                Text(units.alt(s.totalVerticalM), fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Text("  vertical", color = Palette.muted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 4.dp))
            }
            Text(
                "${s.runCount} runs · top ${units.speed(s.topSpeedMps)} · ${units.dist(s.runDistanceM)} · ${Units.duration(s.totalTimeS)}",
                fontSize = 14.sp,
            )
        }
    }
}

// ---- settings ----------------------------------------------------------------------------

@Composable
private fun SettingsTab(units: Units, onUnits: (Units) -> Unit, onDataChanged: () -> Unit = {}) {
    val ctx = LocalContext.current
    val setup = rememberSetupStatus()
    var raw by remember { mutableStateOf(Settings.rawLog(ctx)) }
    val live by TrackingState.state.collectAsStateWithLifecycle()
    var tiles by remember { mutableStateOf(Settings.mapTiles(ctx)) }
    var slope by remember { mutableStateOf(Settings.slopeShading(ctx)) }
    var saver by remember { mutableStateOf(Settings.batterySaver(ctx)) }
    val version = remember {
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Units", modifier = Modifier.weight(1f))
                FilterChip(selected = units.imperial, onClick = { onUnits(Units(true).also { Units.save(ctx, true) }) }, label = { Text("ft · mph") })
                FilterChip(selected = !units.imperial, onClick = { onUnits(Units(false).also { Units.save(ctx, false) }) }, label = { Text("m · km/h") })
            }
        }
        BackupCard()
        SoundCard()
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Raw sensor log")
                    Text(
                        "Full-rate accelerometer, gyro, barometer, GPS. About 20–40 MB a day." +
                            if (RawCopy.supported) " A second copy goes to Download/Frostbyte as you ski. It stays if you delete the day or the app." else "",
                        color = Palette.muted, fontSize = 12.sp,
                    )
                    // While recording the switch works from that moment on.
                    if (live.recording && live.rawLogging) Text("Logging now", color = Palette.good, fontSize = 12.sp)
                    else if (live.recording && raw) Text("Not logging: the phone is nearly full", color = Palette.warn, fontSize = 12.sp)
                }
                Switch(checked = raw, onCheckedChange = { raw = it; Settings.setRawLog(ctx, it); if (live.recording) TrackingService.syncRaw(ctx) })
            }
        }
        RawStoreCard()
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Topo map behind tracks")
                    Text("OpenTopoMap terrain and OpenSnowMap pistes. Tiles download once and stay on the phone for offline use.", color = Palette.muted, fontSize = 12.sp)
                }
                Switch(checked = tiles, onCheckedChange = { tiles = it; Settings.setMapTiles(ctx, it) })
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Steepness shading")
                    Text("Slopes of 25° and up coloured on the map, worked out from elevation tiles.", color = Palette.muted, fontSize = 12.sp)
                }
                Switch(checked = slope, onCheckedChange = { slope = it; Settings.setSlopeShading(ctx, it) })
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Battery saver")
                    Text("GPS every 2 s instead of 5 times a second while riding a lift or on a break.", color = Palette.muted, fontSize = 12.sp)
                }
                Switch(checked = saver, onCheckedChange = { saver = it; Settings.setBatterySaver(ctx, it) })
            }
        }
        SetupCard(setup)
        DemoCard()
        Text("Frostbyte $version", color = Palette.muted, fontSize = 12.sp)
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
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                Text("Tap to hear:", color = Palette.muted, fontSize = 12.sp)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(Cue.entries.toList()) { c ->
                        AssistChip(onClick = { player.play(listOf(c), mode) }, label = { Text(c.spoken) })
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
                            Text(label, color = Palette.muted, fontSize = 13.sp)
                            Text(value, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** Online backup to benpewitt.com with a rhysfuller.com account. */
@Composable
private fun BackupCard() {
    val ctx = LocalContext.current
    val st by Cloud.status.collectAsStateWithLifecycle()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Online backup", fontWeight = FontWeight.SemiBold)
            if (!st.signedIn) {
                Text(
                    "Sign in with your rhysfuller.com account to back up every day to benpewitt.com and get them back after a reinstall or on a new phone.",
                    color = Palette.muted, fontSize = 13.sp,
                )
                Button(onClick = { Cloud.signIn(ctx) }, enabled = !st.busy) { Text("Sign in with rhysfuller.com") }
            } else {
                Text("Signed in as ${st.user ?: "you"}", fontSize = 14.sp)
                if (st.lastSyncMs > 0) Text("Last sync ${SessionStore.title(st.lastSyncMs)}", color = Palette.muted, fontSize = 12.sp)
                Text("Days upload when a recording ends. Sync also restores days missing from this phone.", color = Palette.muted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { Cloud.syncInBackground(ctx) }, enabled = !st.busy) { Text(if (st.busy) "Syncing…" else "Sync now") }
                    TextButton(onClick = { Cloud.signOut(ctx) }, enabled = !st.busy) { Text("Sign out") }
                }
            }
            st.message?.let { Text(it, color = Palette.muted, fontSize = 12.sp) }
        }
    }
}

/** Made-up days on a made-up mountain, to try the charts before real days exist. */
@Composable
private fun DemoCard(onChanged: () -> Unit = {}) {
    val ctx = LocalContext.current
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Demo data", fontWeight = FontWeight.SemiBold)
            Text(
                "Adds 5 made-up days at Keystone, Colorado, on its real lifts and trails (lines, lunch, stops, jumps) so you can try the charts. Marked demo and never uploaded. ${dev.skitracker.core.DemoData.ATTRIBUTION}",
                color = Palette.muted, fontSize = 13.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !busy, onClick = {
                    busy = true; msg = "Generating…"
                    scope.launch {
                        val n = withContext(Dispatchers.Default) { SessionStore.addDemoSeason(ctx) }
                        busy = false; msg = "Added $n demo days. See Days and Season."
                        DataEvents.changed()
                    }
                }) { Text("Add demo days") }
                TextButton(enabled = !busy, onClick = {
                    scope.launch {
                        val n = withContext(Dispatchers.IO) { SessionStore.removeDemos(ctx) }
                        msg = "Removed $n demo days."
                        DataEvents.changed()
                    }
                }) { Text("Remove demo days") }
            }
            msg?.let { Text(it, color = Palette.muted, fontSize = 12.sp) }
        }
    }
}

/** Bumps when days are added or removed outside a recording, so lists reload. */
object DataEvents {
    val version = kotlinx.coroutines.flow.MutableStateFlow(0)
    fun changed() { version.value++ }
}
