package dev.skitracker

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.skitracker.core.AirtimeDetector
import dev.skitracker.core.Edits
import dev.skitracker.core.Geo
import dev.skitracker.core.GpsFix
import dev.skitracker.core.Jump
import dev.skitracker.core.LiftArea
import dev.skitracker.core.LiveClassifier
import dev.skitracker.core.MotionProcessor
import dev.skitracker.core.MotionSample
import dev.skitracker.core.PressureSample
import dev.skitracker.core.RawLog
import dev.skitracker.core.SafeCopy
import dev.skitracker.core.SessionCsv
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.SkiAnalyzer
import dev.skitracker.core.TeeStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream

/**
 * Foreground service that records GPS (1 Hz), barometer (averaged to 1 Hz) and the accelerometer
 * and gyroscope (50 Hz, fed straight into the jump detector and [MotionProcessor]; only jumps
 * and 5 Hz motion slices are stored).
 *
 * Everything runs on one background HandlerThread, so the in-memory lists need no locking.
 * Data is appended to CSV as it arrives, so a crash or kill loses at most a few seconds.
 */
class TrackingService : Service(), SensorEventListener, LocationListener {

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private var wakeLock: PowerManager.WakeLock? = null

    private val gps = ArrayList<GpsFix>()
    private val baro = ArrayList<PressureSample>()
    private val jumps = ArrayList<Jump>()
    private val motion = ArrayList<MotionSample>()
    private val airtime = AirtimeDetector()
    private var motionProc = MotionProcessor()
    private val live = LiveClassifier()
    private var player: CuePlayer? = null

    private var gpsOut: BufferedWriter? = null
    private var baroOut: BufferedWriter? = null
    private var jumpsOut: BufferedWriter? = null
    private var motionOut: BufferedWriter? = null
    /** Optional full-rate raw sensor log (Settings → raw log). Off by default. */
    private var rawOut: RawLog.Writer? = null
    /** The raw log's second copy in Download/Frostbyte. */
    private var rawCopy: SafeCopy? = null
    /** The raw log's own file and when it was started. */
    private var rawFile: Pair<File, Long>? = null

    private var baroSum = 0.0
    private var baroCount = 0
    private var baroBucketStart = -1L

    /** Wall-clock ms at boot; converts sensor/location elapsed-realtime stamps to epoch ms. */
    private var bootWallMs = 0L
    @Volatile private var recording = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("ski-recorder").also { it.start() }
        handler = Handler(thread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> handler.post { stopRecording() }
            else -> if (!recording) startRecording()
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startRecording() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return
        }
        recording = true
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notification("Starting…"), type)

        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SkiTracker:recording")
            .also { it.acquire(12 * 60 * 60 * 1000L) }

        val startMs = System.currentTimeMillis()
        bootWallMs = startMs - SystemClock.elapsedRealtime()
        // Recording again today adds to today, in its own files.
        val (day, dir) = SessionStore.newRecording(this, startMs)
        gpsOut = writer(File(dir, SessionStore.GPS), SessionCsv.GPS_HEADER)
        baroOut = writer(File(dir, SessionStore.BARO), SessionCsv.BARO_HEADER)
        jumpsOut = writer(File(dir, SessionStore.JUMPS), SessionCsv.JUMPS_HEADER)
        motionOut = writer(File(dir, SessionStore.MOTION), SessionCsv.MOTION_HEADER)
        player = CuePlayer(this).also { if (Settings.audio(this) == AudioMode.VOICE) it.prepareVoice() }
        saver = Settings.batterySaver(this)
        gpsSlow = false
        val raw = Settings.rawLog(this)
        if (raw) {
            val file = File(dir, SessionStore.RAW)
            rawFile = file to startMs
            val own = FileOutputStream(file)
            rawCopy = runCatching { RawCopy.start(this, startMs) }.getOrNull()
            rawOut = RawLog.Writer(rawCopy?.let { TeeStream(own, it) } ?: own)
        }

        val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val pressure = sm.getDefaultSensor(Sensor.TYPE_PRESSURE)
        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        pressure?.let { sm.registerListener(this, it, 200_000, handler) }
        accel?.let { sm.registerListener(this, it, 20_000, handler) }
        // Turns and the map line between GPS points. Runs all day: switching it off on lifts would
        // save very little and miss the start of runs, since the live state lags.
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        gyro?.let { sm.registerListener(this, it, 20_000, handler) }
        motionProc = MotionProcessor(hasGyro = gyro != null)

        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        // Ask for 5 Hz; phones whose GPS chip tops out at 1 Hz just deliver 1 Hz.
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, GPS_INTERVAL_MS, 0f, this, thread.looper)

        TrackingState.update {
            LiveState(
                recording = true, sessionId = day, startMs = startMs,
                hasBarometer = pressure != null, hasAccelerometer = accel != null, rawLogging = raw,
            )
        }
        SessionStore.invalidate(day)
        startStats(day, dir)
        handler.postDelayed(refresh, REFRESH_MS)
    }

    private var saver = true
    private var gpsSlow = false

    private fun stopRecording() {
        if (!recording) {
            stopSelf()
            return
        }
        recording = false
        handler.removeCallbacks(refresh)
        stopStats()
        (getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(this)
        (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(this)
        airtime.flush()?.let(::addJump)
        flushBaroBucket()
        listOf(gpsOut, baroOut, jumpsOut, motionOut).forEach { runCatching { it?.close() } }
        runCatching { rawOut?.close() }
        // The copy finishes on its own thread; give it a moment before Android may end the app.
        runCatching { rawCopy?.awaitEnd(2_000) }
        rawFile?.let { (own, startMs) -> if (rawCopy?.whole != true) Thread({ RawCopy.makeWhole(applicationContext, own, startMs) }, "raw-whole").start() }
        rawFile = null
        gpsOut = null; baroOut = null; jumpsOut = null; motionOut = null; rawOut = null; rawCopy = null

        TrackingState.state.value.sessionId?.let(SessionStore::invalidate)
        TrackingState.update { it.copy(recording = false) }

        player?.release()
        player = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        Cloud.syncInBackground(this)
        stopSelf()
    }

    override fun onDestroy() {
        if (recording) {
            // Killed without a stop: close files so the session is still readable.
            handler.post { stopRecording(); thread.quitSafely() }
        } else {
            thread.quitSafely()
        }
        super.onDestroy()
    }

    // ---- data in -------------------------------------------------------------------------

    override fun onLocationChanged(location: Location) {
        if (!recording) return
        val fix = GpsFix(
            tMs = bootWallMs + location.elapsedRealtimeNanos / 1_000_000,
            lat = location.latitude,
            lon = location.longitude,
            altM = if (location.hasAltitude()) location.altitude else Double.NaN,
            speedMps = if (location.hasSpeed()) location.speed.toDouble() else -1.0,
            accuracyM = if (location.hasAccuracy()) location.accuracy.toDouble() else -1.0,
            vAccuracyM = if (location.hasVerticalAccuracy()) location.verticalAccuracyMeters.toDouble() else -1.0,
        )
        gps += fix
        gpsOut?.apply { write(SessionCsv.gpsLine(fix)); newLine() }
        rawSafe { it.gps(
            bootWallMs * 1000 + location.elapsedRealtimeNanos / 1000,
            location.latitude, location.longitude,
            if (location.hasAltitude()) location.altitude.toFloat() else Float.NaN,
            if (location.hasSpeed()) location.speed else Float.NaN,
            if (location.hasAccuracy()) location.accuracy else Float.NaN,
            if (location.hasVerticalAccuracy()) location.verticalAccuracyMeters else Float.NaN,
            if (location.hasBearing()) location.bearing else Float.NaN,
        ) }
        findLifts(fix)
        val cues = live.onGps(fix)
        // Battery saver: slow GPS while the live state says lift or break.
        val slow = saver && live.state in SLOW_STATES
        if (slow != gpsSlow) {
            gpsSlow = slow
            (getSystemService(Context.LOCATION_SERVICE) as LocationManager)
                .requestLocationUpdates(LocationManager.GPS_PROVIDER, if (slow) SLOW_GPS_MS else GPS_INTERVAL_MS, 0f, this, thread.looper)
        }
        if (cues.isNotEmpty()) player?.play(cues.map { it.cue }, Settings.audio(this))
        TrackingState.update {
            it.copy(
                gpsFixes = gps.size, lastAccuracyM = fix.accuracyM, currentSpeedMps = maxOf(fix.speedMps, 0.0),
                liveState = live.state,
                currentAltM = baro.lastOrNull()?.let { b -> Geo.pressureToAltM(b.hPa) + altOffsetM } ?: it.currentAltM,
            )
        }
    }

    private var liftArea: LiftArea? = null
    private var liftTries = 0
    private var nextLiftMs = 0L
    private var nextLiftAskMs = 0L

    /** Gets the lifts around here for the live "Lift line" state, off the recording thread, trying again until there's signal. */
    private fun findLifts(fix: GpsFix) {
        if (fix.tMs < nextLiftMs) return
        nextLiftMs = fix.tMs + 60_000
        if (liftArea?.covers(fix.lat, fix.lon) == true) return
        // What's on the phone every minute (you may have just driven into a preloaded resort), the network less often.
        val ask = fix.tMs >= nextLiftAskMs
        if (ask) nextLiftAskMs = fix.tMs + minOf(++liftTries, 10) * 60_000L
        Thread({
            val a = PisteRepo.liftsAt(applicationContext, fix.lat, fix.lon) ?: if (ask) PisteRepo.lifts(applicationContext, fix.lat, fix.lon) else null
            handler.post {
                if (a == null || !recording) return@post
                liftArea = a
                liftTries = 0
                live.lifts = a.points
                TrackingState.update { it.copy(liftsMapped = a.points.size) }
            }
        }, "ski-lifts").apply { isDaemon = true; start() }
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
    override fun onProviderEnabled(provider: String) = Unit
    override fun onProviderDisabled(provider: String) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        if (!recording) return
        val tMs = bootWallMs + event.timestamp / 1_000_000
        rawSafe { w ->
            val tUs = bootWallMs * 1000 + event.timestamp / 1000
            val v = event.values
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> w.vec(RawLog.ACCEL, tUs, v[0], v[1], v[2])
                Sensor.TYPE_GYROSCOPE -> w.vec(RawLog.GYRO, tUs, v[0], v[1], v[2])
                Sensor.TYPE_PRESSURE -> w.pressure(tUs, v[0])
            }
        }
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val x = event.values[0].toDouble(); val y = event.values[1].toDouble(); val z = event.values[2].toDouble()
                live.onAccel(tMs, x, y, z)
                airtime.onSample(tMs, x, y, z)?.let(::addJump)
                motionProc.onAccel(bootWallMs * 1000 + event.timestamp / 1000, x, y, z)?.let {
                    motion += it
                    motionOut?.apply { write(SessionCsv.motionLine(it)); newLine() }
                }
            }

            Sensor.TYPE_GYROSCOPE -> motionProc.onGyro(
                bootWallMs * 1000 + event.timestamp / 1000,
                event.values[0].toDouble(), event.values[1].toDouble(), event.values[2].toDouble(),
            )

            Sensor.TYPE_PRESSURE -> {
                if (baroBucketStart < 0) baroBucketStart = tMs
                baroSum += event.values[0]
                baroCount++
                if (tMs - baroBucketStart >= 1000) flushBaroBucket()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun flushBaroBucket() {
        if (baroCount == 0) return
        val p = PressureSample(baroBucketStart + 500, baroSum / baroCount)
        baro += p
        live.onPressure(p.tMs, p.hPa)
        baroOut?.apply { write(SessionCsv.baroLine(p)); newLine() }
        baroSum = 0.0; baroCount = 0; baroBucketStart = -1
    }

    /** Raw logging must never take the recording down: on a write error (disk full) it just stops. */
    private inline fun rawSafe(block: (RawLog.Writer) -> Unit) {
        val w = rawOut ?: return
        try {
            block(w)
        } catch (e: java.io.IOException) {
            endRaw()
        }
    }

    private fun endRaw() {
        runCatching { rawOut?.close() }
        runCatching { rawCopy?.close() }
        rawOut = null
        rawCopy = null
        TrackingState.update { it.copy(rawLogging = false, rawCopy = false) }
    }

    private fun addJump(j: Jump) {
        jumps += j
        jumpsOut?.apply { write(SessionCsv.jumpLine(j)); newLine(); flush() }
    }

    // ---- live summary --------------------------------------------------------------------

    private val refresh = object : Runnable {
        override fun run() {
            if (!recording) return
            listOf(gpsOut, baroOut, motionOut).forEach { runCatching { it?.flush() } }
            rawSafe { it.flush() }
            // Nearly full phone: the raw log gives way, so the recording itself can go on.
            if (rawOut != null && filesDir.usableSpace < RAW_MIN_FREE) endRaw()
            TrackingState.update { it.copy(rawCopy = rawCopy?.active == true) }
            val u = Units.fromPrefs(this@TrackingService)
            val s = TrackingState.state.value.summary
            val text = LiveLabels.of(live.state) +
                if (s == null) "" else " · ${s.runCount} runs · ${u.alt(s.totalVerticalM)} vert · top ${u.speed(s.topSpeedMps)}"
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    // ---- today's stats -------------------------------------------------------------------

    private var statsThread: HandlerThread? = null
    @Volatile private var statsBusy = false
    /** How long the last round took: late in the day it is the whole day's data every time. */
    @Volatile private var statsCostMs = 0L
    private var lastStatsMs = 0L
    /** GPS-anchored altitude minus plain barometer altitude, to keep "now" live between rounds. */
    @Volatile private var altOffsetM = Double.NaN

    private val stats = object : Runnable {
        override fun run() {
            if (!recording) return
            val now = SystemClock.elapsedRealtime()
            // Every 30 s. With nobody looking, never more than about 3 % of the time, to save battery.
            if (TrackingState.watched || now - lastStatsMs >= statsCostMs * 30) updateStats()
            handler.postDelayed(this, STATS_MS)
        }
    }

    private var day: String = ""
    private var part: File? = null
    /** Today's earlier recordings, each analysed by itself. Only used on the stats thread. */
    private var earlier: List<SessionSummary>? = null

    private fun startStats(day: String, part: File) {
        this.day = day
        this.part = part
        earlier = null
        statsThread = HandlerThread("ski-stats", android.os.Process.THREAD_PRIORITY_BACKGROUND).also { it.start() }
        TrackingState.onWatch = { handler.post { if (recording) updateStats() } }
        handler.post(stats)
    }

    private fun stopStats() {
        TrackingState.onWatch = null
        handler.removeCallbacks(stats)
        statsThread?.quitSafely()
        statsThread = null
    }

    /** Works out the whole day so far on its own thread, from a copy, so the recording never waits. */
    private fun updateStats() {
        if (statsBusy) return
        statsBusy = true
        lastStatsMs = SystemClock.elapsedRealtime()
        val g = ArrayList(gps); val b = ArrayList(baro); val j = ArrayList(jumps); val m = ArrayList(motion)
        val posted = statsThread?.looper?.let { Handler(it) }?.post {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val before = earlier ?: SessionStore.parts(this, day).filter { it != part }.map(SessionStore::loadPart).also { earlier = it }
                val own = SkiAnalyzer.analyze(g, b, j, m)
                val s = SessionSummary.join(before + own).let { d -> SessionStore.edits(this, day).let { e -> if (e.isEmpty()) d else Edits.apply(d, e) } }
                val last = own.track.lastOrNull()
                if (last != null && b.isNotEmpty()) altOffsetM = last.altM - Geo.pressureToAltM(b.last().hPa)
                if (recording) TrackingState.update { it.copy(summary = s, currentAltM = if (b.isEmpty()) last?.altM ?: Double.NaN else it.currentAltM) }
            } catch (e: Exception) {
                android.util.Log.w("Frostbyte", "Stats round failed", e) // the recording goes on; the next round tries again
            } finally {
                statsCostMs = SystemClock.elapsedRealtime() - t0
                statsBusy = false
            }
        }
        if (posted != true) statsBusy = false
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Recording", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TrackingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_ski)
            .setContentTitle("Recording ski day")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun writer(f: File, header: String): BufferedWriter =
        f.bufferedWriter().also { it.write(header); it.newLine() }

    companion object {
        private const val CHANNEL = "recording"
        private const val NOTIF_ID = 1
        private const val REFRESH_MS = 10_000L
        private const val STATS_MS = 30_000L
        private const val RAW_MIN_FREE = 250L * 1024 * 1024
        private const val GPS_INTERVAL_MS = 200L
        private const val SLOW_GPS_MS = 2000L
        private val SLOW_STATES = setOf(dev.skitracker.core.LiveState.LIFT, dev.skitracker.core.LiveState.BREAK)
        const val ACTION_STOP = "dev.skitracker.STOP"

        fun start(ctx: Context) =
            ContextCompat.startForegroundService(ctx, Intent(ctx, TrackingService::class.java))

        fun stop(ctx: Context) =
            ctx.startService(Intent(ctx, TrackingService::class.java).setAction(ACTION_STOP))
    }
}
