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
import dev.skitracker.core.ForgotStop
import dev.skitracker.core.Geo
import dev.skitracker.core.GpsFix
import dev.skitracker.core.GpsGap
import dev.skitracker.core.Jump
import dev.skitracker.core.LiftArea
import dev.skitracker.core.LineFile
import dev.skitracker.core.LiveClassifier
import dev.skitracker.core.MotionFeed
import dev.skitracker.core.MotionSample
import dev.skitracker.core.MotionWatch
import dev.skitracker.core.PressureSample
import dev.skitracker.core.RawLog
import dev.skitracker.core.SafeCopy
import dev.skitracker.core.SessionCsv
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.SkiAnalyzer
import dev.skitracker.core.TeeStream
import dev.skitracker.core.Zones
import java.io.File
import java.io.FileOutputStream
import java.time.ZoneId

/**
 * Foreground service that records GPS (1 Hz), barometer (averaged to 1 Hz) and the accelerometer
 * and gyroscope (50 Hz, fed straight into the jump detector and [MotionProcessor]; only jumps
 * and 5 Hz motion slices are stored).
 *
 * Everything runs on one background HandlerThread, so the in-memory lists need no locking.
 * Data is appended to CSV as it arrives, so a crash or kill loses at most a few seconds, and the
 * recording then goes on by itself where it can (see [Recovery]).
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
    private var motionFeed = MotionFeed()
    private var motionWatch: MotionWatch? = null
    private val live = LiveClassifier()
    private var player: CuePlayer? = null

    /** One recording: its place and its files. A forgotten Stop makes a second one on the next day. */
    private class Rec(val day: String, val dir: File, val startMs: Long) {
        val gps = LineFile(File(dir, SessionStore.GPS), SessionCsv.GPS_HEADER)
        val baro = LineFile(File(dir, SessionStore.BARO), SessionCsv.BARO_HEADER)
        val jumps = LineFile(File(dir, SessionStore.JUMPS), SessionCsv.JUMPS_HEADER)
        val motion = LineFile(File(dir, SessionStore.MOTION), SessionCsv.MOTION_HEADER)
        val files = listOf(gps, baro, jumps, motion)
        /** Today's earlier recordings, each analysed by itself. Only used on the stats thread. */
        var earlier: List<SessionSummary>? = null
    }
    @Volatile private var rec: Rec? = null
    /** Files of a finished recording that a full phone hasn't taken yet. */
    private val unsaved = ArrayList<LineFile>()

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
    /** From Stop until everything is written down; a START in between waits for that. */
    @Volatile private var stopping = false
    private var startAgain = false

    private var forgot = ForgotStop()
    private var gap = GpsGap(0)
    private var locationOff = false
    private var armedMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("ski-recorder").also { it.start() }
        handler = Handler(thread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val endAt = intent.getLongExtra(EXTRA_END, 0L)
                handler.post { stopRecording(endAt) }
                return START_NOT_STICKY
            }
            ACTION_RAW -> handler.post { if (recording) syncRaw() else stopIfIdle() }
            ACTION_KEEP_GOING -> handler.post { if (recording) keepGoing() else stopIfIdle() }
            // No intent: Android brought the recorder back after the app was killed.
            null, ACTION_RESUME -> if (!recording && !stopping) resume(byAndroid = intent == null)
            else -> if (stopping) {
                startAgain = true
                // Android ends an app that is started this way and doesn't show a notification at once.
                runCatching { ServiceCompat.startForeground(this, NOTIF_ID, notification("Saving what came before…", stoppable = false), fgType) }
            } else if (!recording) startRecording()
        }
        // Killed while recording: come back.
        return if (recording) START_STICKY else START_NOT_STICKY
    }

    private val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0

    private fun stopIfIdle() { if (!recording && !stopping) stopSelf() }

    /** Goes on with a recording the app was killed under, as the next part of the day. */
    private fun resume(byAndroid: Boolean) {
        val c = Recovery.cut(this)
        when {
            c == null -> {
                if (!byAndroid) { startRecording(); return }
                stopSelf()
            }
            // Otherwise Recovery has checked this already, and Android insists on the notification.
            byAndroid && (!Recovery.goesOn(this, c) || !SetupStatus.read(this).backgroundLocation) -> { Alerts.stopped(this, c.lastMs); stopSelf() }
            else -> startRecording(c)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRecording(after: Recovery.Cut? = null) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            after?.let { Alerts.stopped(this, it.lastMs) }
            stopSelf()
            return
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, notification("Starting…"), fgType)
        } catch (e: RuntimeException) {
            // Android won't have it from the background: say so instead of dying again.
            if (after == null) throw e
            Alerts.stopped(this, after.lastMs)
            stopSelf()
            return
        }
        recording = true
        gps.clear(); baro.clear(); jumps.clear(); motion.clear()

        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SkiTracker:recording")
            .also { it.setReferenceCounted(false); it.acquire(WAKE_MS) }

        val startMs = System.currentTimeMillis()
        bootWallMs = startMs - SystemClock.elapsedRealtime()
        player = CuePlayer(this).also { if (Settings.audio(this) == AudioMode.VOICE) it.prepareVoice() }
        saver = Settings.batterySaver(this)
        gpsSlow = false
        gap = GpsGap(startMs)
        locationOff = false

        val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val pressure = sm.getDefaultSensor(Sensor.TYPE_PRESSURE)
        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        motionFeed = MotionFeed(hasGyro = gyro != null)
        motionWatch = MotionWatch(SystemClock.elapsedRealtime(), hasAccel = accel != null, hasGyro = gyro != null)
        TrackingState.update {
            LiveState(recording = true, startMs = startMs, hasBarometer = pressure != null, hasAccelerometer = accel != null)
        }
        begin(startMs)
        startStats()

        pressure?.let { sm.registerListener(this, it, 200_000, handler) }
        accel?.let { sm.registerListener(this, it, 20_000, handler) }
        // Turns and the map line between GPS points. Runs all day: switching it off on lifts would
        // save very little and miss the start of runs, since the live state lags.
        gyro?.let { sm.registerListener(this, it, 20_000, handler) }

        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        // Ask for 5 Hz; phones whose GPS chip tops out at 1 Hz just deliver 1 Hz.
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, GPS_INTERVAL_MS, 0f, this, thread.looper)
        handler.postDelayed(refresh, REFRESH_MS)
    }

    /** Opens the files of a new recording: a new day, or one more part of today, in its own files. */
    private fun begin(startMs: Long) {
        val (day, dir) = SessionStore.newRecording(this, startMs)
        rec = Rec(day, dir, startMs)
        if (Settings.rawLog(this)) startRaw(File(dir, SessionStore.RAW), startMs)
        Recovery.begin(this, day, startMs)
        armedMs = SystemClock.elapsedRealtime()
        TrackingState.update { it.copy(sessionId = day, startMs = startMs, summary = null, gpsFixes = 0, rawLogging = rawOut != null) }
        SessionStore.invalidate(day)
    }

    /** Writes out and closes the files of the recording. What a full phone refuses stays in [unsaved]. */
    private fun finish() {
        airtime.flush()?.let(::addJump)
        addMotion(motionFeed.drain())
        flushBaroBucket()
        rec?.files?.filterTo(unsaved) { !it.close() }
        closeRaw()
        rec?.day?.let(SessionStore::invalidate)
    }

    /** Still on the next morning: what comes now is another day. */
    private fun nextDay(nowMs: Long) {
        finish()
        gps.clear(); baro.clear(); jumps.clear(); motion.clear()
        bootWallMs = nowMs - SystemClock.elapsedRealtime()
        begin(nowMs)
        updateStats()
    }

    private fun startRaw(file: File, startMs: Long) {
        // Below this it would be stopped again at once.
        if (filesDir.usableSpace < RAW_MIN_FREE) return
        try {
            val own = FileOutputStream(file)
            rawFile = file to startMs
            rawCopy = runCatching { RawCopy.start(this, startMs) }.getOrNull()
            rawOut = RawLog.Writer(rawCopy?.let { TeeStream(own, it) } ?: own)
        } catch (_: java.io.IOException) {
            rawOut = null; rawCopy = null; rawFile = null
        }
    }

    private fun closeRaw() {
        runCatching { rawOut?.close() }
        // The copy finishes on its own thread; give it a moment before Android may end the app.
        runCatching { rawCopy?.awaitEnd(2_000) }
        rawFile?.let { (own, startMs) -> if (rawCopy?.whole != true) Thread({ RawCopy.makeWhole(applicationContext, own, startMs) }, "raw-whole").start() }
        rawFile = null; rawOut = null; rawCopy = null
    }

    /** The raw log was switched on or off during the recording: do that now. */
    private fun syncRaw() {
        val on = Settings.rawLog(this)
        val dir = rec?.dir ?: return
        val now = System.currentTimeMillis()
        if (rawFile != null && (!on || rawOut == null)) closeRaw()
        if (on && rawOut == null) startRaw(File(dir, SessionStore.rawName(now)), now)
        TrackingState.update { it.copy(rawLogging = rawOut != null, rawCopy = false) }
    }

    private var saver = true
    private var gpsSlow = false

    /** [endAtMs]: also end the day there, leaving out what was recorded after (the drive home). */
    private fun stopRecording(endAtMs: Long = 0L) {
        if (!recording) {
            if (stopping) return
            // Stop on a notification that outlived the recorder: then this is what ends the recording.
            Recovery.end(this)
            Alerts.cancel(this, Alerts.STILL_SKIING)
            if (endAtMs > 0) runCatching { SessionStore.endDayAt(this, endAtMs); DataEvents.changed() }
            stopSelf()
            return
        }
        stopping = true
        recording = false
        handler.removeCallbacks(refresh)
        stopStats()
        (getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(this)
        (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(this)
        finish()
        if (endAtMs > 0) runCatching { SessionStore.endDayAt(this, endAtMs) }
        Recovery.end(this)
        Alerts.cancel(this, Alerts.GPS)
        Alerts.cancel(this, Alerts.STORAGE)
        Alerts.cancel(this, Alerts.STILL_SKIING)

        TrackingState.update { it.copy(recording = false, unsaved = unsaved.isNotEmpty(), ask = null, gps = GpsTrouble.NONE, storage = Storage.OK) }
        player?.release()
        player = null
        if (unsaved.isEmpty()) leave() else {
            Alerts.unsaved(this)
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification("Waiting for room on the phone to save today", stoppable = false))
            handler.postDelayed(saveRest, REFRESH_MS)
        }
    }

    /** After Stop on a full phone: keeps trying, since memory is the only place the rest of the day is. */
    private val saveRest = object : Runnable {
        override fun run() {
            unsaved.removeAll { it.close() }
            if (unsaved.isNotEmpty()) { wakeLock?.acquire(WAKE_MS); handler.postDelayed(this, REFRESH_MS); return }
            TrackingState.state.value.sessionId?.let(SessionStore::invalidate)
            TrackingState.update { it.copy(unsaved = false) }
            DataEvents.changed()
            Alerts.cancel(this@TrackingService, Alerts.STORAGE)
            leave()
        }
    }

    private fun leave() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        Cloud.syncInBackground(this)
        // On the main thread, where starts arrive, so none can slip in between.
        mainExecutor().execute {
            stopping = false
            if (startAgain) { startAgain = false; startRecording(); return@execute }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun mainExecutor() = ContextCompat.getMainExecutor(this)

    override fun onDestroy() {
        if (recording) {
            // Ended by Android without a stop: close the files so the day is readable. Not Recovery.end: it was cut off.
            recording = false
            handler.removeCallbacks(refresh)
            stopStats()
            (getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(this)
            (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(this)
            handler.post {
                finish()
                TrackingState.update { it.copy(recording = false) }
                wakeLock?.let { if (it.isHeld) it.release() }
                player?.release()
                thread.quitSafely()
            }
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
        rec?.gps?.line(SessionCsv.gpsLine(fix))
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
        gap.onFix(fix.tMs, baroAltM())
        forgot.onGps(fix, live.state, live.lifts)
        showAsk()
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
    override fun onProviderEnabled(provider: String) = setLocationOff(false)
    /** Also called right at the start if Location is off then. */
    override fun onProviderDisabled(provider: String) = setLocationOff(true)

    private fun setLocationOff(off: Boolean) {
        if (!recording || off == locationOff) return
        locationOff = off
        if (off) Alerts.locationOff(this) else { Alerts.cancel(this, Alerts.GPS); gap = GpsGap(System.currentTimeMillis()) }
        checkGps()
        showNotification()
    }

    private fun baroAltM(): Double = baro.lastOrNull()?.let { Geo.pressureToAltM(it.hPa) } ?: Double.NaN

    /** Location off, or no positions coming in though it is on. */
    private fun checkGps() {
        val level = if (locationOff) GpsGap.Level.NONE else gap.check(System.currentTimeMillis(), baroAltM())
        val trouble = if (locationOff) GpsTrouble.LOCATION_OFF else if (level != GpsGap.Level.NONE) GpsTrouble.NO_GPS else GpsTrouble.NONE
        val before = TrackingState.state.value.gps
        if (level == GpsGap.Level.LOUD) Alerts.noGps(this, gap.sinceMs())
        else if (trouble == GpsTrouble.NONE && before != GpsTrouble.NONE) Alerts.cancel(this, Alerts.GPS)
        if (trouble != before) TrackingState.update { it.copy(gps = trouble, gpsLostMs = gap.sinceMs()) }
    }

    // ---- forgotten stop --------------------------------------------------------------------

    private fun showAsk() {
        val a = forgot.ask
        if (a == TrackingState.state.value.ask) return
        TrackingState.update { it.copy(ask = a) }
        if (a != null) Alerts.stillSkiing(this, a) else Alerts.cancel(this, Alerts.STILL_SKIING)
    }

    private fun keepGoing() {
        forgot.keepGoing(System.currentTimeMillis())
        showAsk()
    }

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
        // A reading that isn't a number would spoil every average it gets into. The raw log keeps it as it came.
        val used = if (event.sensor.type == Sensor.TYPE_PRESSURE) 1 else 3
        for (i in 0 until used) if (!event.values[i].isFinite()) return
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val x = event.values[0].toDouble(); val y = event.values[1].toDouble(); val z = event.values[2].toDouble()
                live.onAccel(tMs, x, y, z)
                airtime.onSample(tMs, x, y, z)?.let(::addJump)
                motionWatch?.onAccel(x, y, z)
                addMotion(motionFeed.onAccel(bootWallMs * 1000 + event.timestamp / 1000, x, y, z))
            }

            Sensor.TYPE_GYROSCOPE -> {
                val x = event.values[0].toDouble(); val y = event.values[1].toDouble(); val z = event.values[2].toDouble()
                motionWatch?.onGyro(x, y, z)
                addMotion(motionFeed.onGyro(bootWallMs * 1000 + event.timestamp / 1000, x, y, z))
            }

            Sensor.TYPE_PRESSURE -> {
                // Also when the time went back: the one before was stamped wrong.
                if (baroBucketStart < 0 || tMs < baroBucketStart - 1000) { baroBucketStart = tMs; baroSum = 0.0; baroCount = 0 }
                baroSum += event.values[0]
                baroCount++
                if (tMs - baroBucketStart >= 1000) flushBaroBucket()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun addMotion(l: List<MotionSample>) {
        for (m in l) {
            motion += m
            rec?.motion?.line(SessionCsv.motionLine(m))
        }
    }

    /** No motion readings coming in: switch the sensor off and on again, and say so if that doesn't help. */
    private fun checkMotion() {
        val w = motionWatch ?: return
        val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        for (which in w.check(SystemClock.elapsedRealtime())) {
            val s = sm.getDefaultSensor(if (which == MotionWatch.Which.GYRO) Sensor.TYPE_GYROSCOPE else Sensor.TYPE_ACCELEROMETER) ?: continue
            sm.unregisterListener(this, s)
            val ok = sm.registerListener(this, s, 20_000, handler)
            android.util.Log.w("Frostbyte", "No readings from $which, switched it on again: $ok")
        }
        val lost = w.lostMs().let { if (it == 0L) 0L else System.currentTimeMillis() - (SystemClock.elapsedRealtime() - it) }
        if ((lost == 0L) != (TrackingState.state.value.motionLostMs == 0L)) TrackingState.update { it.copy(motionLostMs = lost) }
    }

    private fun flushBaroBucket() {
        if (baroCount == 0) return
        val p = PressureSample(baroBucketStart + 500, baroSum / baroCount)
        baro += p
        live.onPressure(p.tMs, p.hPa)
        rec?.baro?.line(SessionCsv.baroLine(p))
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
        TrackingState.update { it.copy(rawLogging = false, rawCopy = false) }
    }

    private fun addJump(j: Jump) {
        jumps += j
        rec?.jumps?.run { line(SessionCsv.jumpLine(j)); if (!failing) flush() }
    }

    // ---- live summary --------------------------------------------------------------------

    private val refresh = object : Runnable {
        override fun run() {
            if (!recording) return
            val now = System.currentTimeMillis()
            save()
            rawSafe { it.flush() }
            // Nearly full phone: the raw log gives way, so the recording itself can go on.
            if (rawOut != null && filesDir.usableSpace < RAW_MIN_FREE) endRaw()
            TrackingState.update { it.copy(rawCopy = rawOut != null && rawCopy?.active == true) }
            Recovery.alive(this@TrackingService)
            val up = SystemClock.elapsedRealtime()
            if (up - armedMs >= Recovery.ALARM_MS / 2) { Recovery.arm(this@TrackingService); armedMs = up }
            // Renewed as it goes: a long day must not outlast it.
            wakeLock?.acquire(WAKE_MS)
            checkGps()
            checkMotion()
            forgot.onTick(now, baroAltM())
            showAsk()
            rec?.let { if (Zones.isNewDay(it.startMs, now, ZoneId.systemDefault())) nextDay(now) }
            showNotification()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    /** Writes down what's new. On a full phone it stays in memory and is tried again next time. */
    private fun save() {
        val ok = rec?.files?.map { it.flush() }?.all { it } != false
        unsaved.removeAll { it.close() }
        val before = TrackingState.state.value.storage
        val free = filesDir.usableSpace
        val now = when {
            !ok || unsaved.isNotEmpty() -> Storage.FULL
            free < LOW_FREE || (before != Storage.OK && free < LOW_FREE * 5 / 4) -> Storage.LOW
            else -> Storage.OK
        }
        if (now == before) return
        TrackingState.update { it.copy(storage = now) }
        if (now == Storage.OK) Alerts.cancel(this, Alerts.STORAGE)
        else {
            // From nearly full to full is news of its own; back again isn't.
            if (now == Storage.FULL) Alerts.cancel(this, Alerts.STORAGE)
            Alerts.storage(this, full = now == Storage.FULL)
        }
    }

    private fun showNotification() {
        val st = TrackingState.state.value
        val u = Units.fromPrefs(this)
        val s = st.summary
        val text = when {
            st.storage == Storage.FULL -> "Phone is full. Free up some space."
            st.gps == GpsTrouble.LOCATION_OFF -> "Location is off. Runs aren't being recorded."
            else -> (if (st.gps == GpsTrouble.NO_GPS) "No GPS since ${SessionStore.clock(st.gpsLostMs)}" else LiveLabels.of(live.state)) +
                if (s == null) "" else " · ${s.runCount} runs · ${u.alt(s.totalVerticalM)} vert · top ${u.speed(s.topSpeedMps)}"
        }
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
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

    private fun startStats() {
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
        val r = rec
        if (statsBusy || r == null) return
        statsBusy = true
        lastStatsMs = SystemClock.elapsedRealtime()
        val g = ArrayList(gps); val b = ArrayList(baro); val j = ArrayList(jumps); val m = ArrayList(motion)
        val posted = statsThread?.looper?.let { Handler(it) }?.post {
            val t0 = SystemClock.elapsedRealtime()
            try {
                SessionStore.heavy {
                    val before = r.earlier ?: SessionStore.parts(this, r.day).filter { it != r.dir }.map(SessionStore::loadPart).also { e ->
                        r.earlier = e
                        if (e.any { it.liftCount > 0 }) handler.post { forgot.skied = true }
                    }
                    val own = SkiAnalyzer.analyze(g, b, j, m)
                    val s = SessionSummary.join(before + own).let { d -> SessionStore.edits(this, r.day).let { e -> if (e.isEmpty()) d else Edits.apply(d, e) } }
                    val last = own.track.lastOrNull()
                    if (last != null && b.isNotEmpty()) altOffsetM = last.altM - Geo.pressureToAltM(b.last().hPa)
                    if (recording && rec === r) TrackingState.update { it.copy(summary = s, currentAltM = if (b.isEmpty()) last?.altM ?: Double.NaN else it.currentAltM) }
                }
            } catch (e: Exception) {
                android.util.Log.w("Frostbyte", "Stats round failed", e) // the recording goes on; the next round tries again
            } catch (e: OutOfMemoryError) {
                android.util.Log.w("Frostbyte", "No memory for the stats", e)
            } finally {
                statsCostMs = SystemClock.elapsedRealtime() - t0
                statsBusy = false
            }
        }
        if (posted != true) statsBusy = false
    }

    private fun notification(text: String, stoppable: Boolean = true): Notification {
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
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_ski)
            .setContentTitle(if (stoppable) "Recording ski day" else "Saving ski day")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .apply { if (stoppable) addAction(0, "Stop", intentFor(this@TrackingService, 1, ACTION_STOP)) }
            .build()
    }

    companion object {
        private const val CHANNEL = "recording"
        private const val NOTIF_ID = 1
        private const val REFRESH_MS = 10_000L
        private const val STATS_MS = 30_000L
        private const val RAW_MIN_FREE = 250L * 1024 * 1024
        /** A day takes 5 to 30 MB, but Android can refuse apps the last 150 MB or so. */
        private const val LOW_FREE = 300L * 1024 * 1024
        private const val START_FREE = 60L * 1024 * 1024

        /** Whether there's room to start: some space left, and Android really lets the app use it. */
        fun hasRoom(ctx: Context): Boolean {
            if (ctx.filesDir.usableSpace < START_FREE) return false
            val f = File(ctx.noBackupFilesDir, "room")
            return try {
                FileOutputStream(f).use { it.write(ByteArray(1024 * 1024)); it.fd.sync() }
                true
            } catch (_: java.io.IOException) {
                false
            } finally {
                f.delete()
            }
        }
        private const val WAKE_MS = 30 * 60_000L
        private const val GPS_INTERVAL_MS = 200L
        private const val SLOW_GPS_MS = 2000L
        private val SLOW_STATES = setOf(dev.skitracker.core.LiveState.LIFT, dev.skitracker.core.LiveState.BREAK)
        const val ACTION_STOP = "dev.skitracker.STOP"
        const val ACTION_RESUME = "dev.skitracker.RESUME"
        const val ACTION_RAW = "dev.skitracker.RAW"
        const val ACTION_KEEP_GOING = "dev.skitracker.KEEP_GOING"
        private const val EXTRA_END = "end"

        fun start(ctx: Context) =
            ContextCompat.startForegroundService(ctx, Intent(ctx, TrackingService::class.java))

        /** [endAtMs]: end the day there too, leaving out what came after. */
        fun stop(ctx: Context, endAtMs: Long = 0L) = send(ctx, ACTION_STOP, endAtMs)
        fun keepGoing(ctx: Context) = send(ctx, ACTION_KEEP_GOING)
        /** Has a running recording follow the raw log switch. */
        fun syncRaw(ctx: Context) = send(ctx, ACTION_RAW)

        private fun send(ctx: Context, action: String, endAtMs: Long = 0L) {
            ctx.startService(Intent(ctx, TrackingService::class.java).setAction(action).putExtra(EXTRA_END, endAtMs))
        }

        fun intentFor(ctx: Context, code: Int, action: String, endAtMs: Long = 0L): PendingIntent = PendingIntent.getService(
            ctx, code, Intent(ctx, TrackingService::class.java).setAction(action).putExtra(EXTRA_END, endAtMs),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
