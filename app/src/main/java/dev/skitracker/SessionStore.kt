package dev.skitracker

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import dev.skitracker.core.DayDigest
import dev.skitracker.core.DayRecord
import dev.skitracker.core.Edit
import dev.skitracker.core.Edits
import dev.skitracker.core.Gpx
import dev.skitracker.core.LastOnes
import dev.skitracker.core.MotionRebuild
import dev.skitracker.core.MotionSample
import dev.skitracker.core.SafeFile
import dev.skitracker.core.SessionCsv
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.SkiAnalyzer
import dev.skitracker.core.Zones
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Days live in files/sessions/<startMs>/ as raw CSV. Recording again the same day goes into its own
 * folder inside that one (part-<startMs>/), so it can't damage what's there, and is joined on load. Summaries are recomputed from the raw
 * data when the app or the day changed, so improving the analyzer improves old sessions too.
 */
object SessionStore {
    const val GPS = "gps.csv"
    const val BARO = "baro.csv"
    const val JUMPS = "jumps.csv"
    const val MOTION = "motion.csv"
    /** Made again from the raw log (see [rebuildMotion]); used instead of [MOTION], which stays as it was. */
    const val MOTION_RAW = "motion-raw.csv"
    const val RAW = "raw.bin.gz"

    /** The last days opened in full. Never more: a season of them doesn't fit in memory. */
    private val cache = LastOnes<SessionSummary>(2)

    private val oneAtATime = ReentrantLock(true)

    /** Runs [work] on whole days, one such piece at a time, so memory only ever has to hold one. */
    fun <T> heavy(work: () -> T): T = oneAtATime.withLock { work() }

    private fun root(ctx: Context) = File(ctx.filesDir, "sessions").apply { mkdirs() }

    fun dir(ctx: Context, id: String): File = File(root(ctx), id)

    private const val PART = "part-"

    /** The day a recording started at [ms] would continue: the latest one from the same date. */
    fun dayFor(ctx: Context, ms: Long): String? {
        val today = Zones.date(ms, ZoneId.systemDefault())
        return list(ctx).firstOrNull { id -> id.toLongOrNull()?.let { Zones.date(it, zoneOrHere(ctx, id)) == today } == true && !isDemo(ctx, id) }
    }

    private const val ZONE = "zone.txt"
    private val zones = ConcurrentHashMap<String, Optional<ZoneId>>()

    /** The time zone the day was recorded in; null for days from before 0.22, which didn't note it. */
    fun zone(ctx: Context, id: String): ZoneId? = zones.getOrPut(id) {
        Optional.ofNullable(runCatching { File(dir(ctx, id), ZONE).takeIf { it.exists() }?.readText() }.getOrNull().let(Zones::parse))
    }.orElse(null)

    fun zoneOrHere(ctx: Context, id: String): ZoneId = zone(ctx, id) ?: ZoneId.systemDefault()

    /** Makes the folder for a new recording: a new day, or one more part of today. Returns the day's id and the folder. */
    fun newRecording(ctx: Context, startMs: Long): Pair<String, File> {
        val id = dayFor(ctx, startMs)
        val dir = if (id == null) dir(ctx, startMs.toString()) else File(dir(ctx, id), PART + startMs)
        dir.mkdirs()
        if (id == null) {
            runCatching { SafeFile.write(File(dir, ZONE), ZoneId.systemDefault().id) }
            zones.remove(startMs.toString())
        }
        return (id ?: startMs.toString()) to dir
    }

    /** The day's recordings, first to last. */
    fun parts(ctx: Context, id: String): List<File> {
        val d = dir(ctx, id)
        return listOf(d) + (d.listFiles { f -> f.isDirectory && f.name.startsWith(PART) }?.sortedBy { it.name.removePrefix(PART).toLongOrNull() ?: 0 } ?: emptyList())
    }

    /** True while this day is being recorded: its files are still growing. */
    fun isRecording(id: String): Boolean = TrackingState.state.value.let { it.recording && it.sessionId == id }

    /** Newest first. */
    fun list(ctx: Context): List<String> =
        root(ctx).listFiles { f -> f.isDirectory }?.map { it.name }?.sortedDescending() ?: emptyList()

    const val EDITS = "edits.txt"

    /** Hand fixes for a day (see Edits), oldest first. */
    fun edits(ctx: Context, id: String): List<Edit> =
        File(dir(ctx, id), EDITS).takeIf { it.exists() }?.let { Edits.parse(it.readText()) } ?: emptyList()

    /** Throws if the phone is full; the fixes made before are kept then. */
    fun saveEdits(ctx: Context, id: String, edits: List<Edit>) {
        val f = File(dir(ctx, id), EDITS)
        if (edits.isEmpty()) f.delete() else SafeFile.write(f, Edits.format(edits))
        cache.remove(id)
    }

    /** Leaves out what was recorded after [endMs] on the day it belongs to, as a trim that can be undone. */
    fun endDayAt(ctx: Context, endMs: Long) {
        val id = list(ctx).firstOrNull { !isDemo(ctx, it) && (it.toLongOrNull() ?: Long.MAX_VALUE) < endMs } ?: return
        saveEdits(ctx, id, edits(ctx, id) + Edit.Trim(id.toLong() - 60_000, endMs, System.currentTimeMillis()))
    }

    /** The day with its hand fixes applied. */
    fun load(ctx: Context, id: String, useCache: Boolean = true): SessionSummary {
        if (useCache) cache[id]?.let { return it }
        val e = edits(ctx, id)
        val s = heavy { loadUnedited(ctx, id).let { if (e.isEmpty()) it else Edits.apply(it, e) } }
        if (useCache && !isRecording(id)) cache[id] = s
        return s
    }

    /** The day as the analyzer sees it, without hand fixes. */
    fun loadUnedited(ctx: Context, id: String): SessionSummary = heavy {
        SessionSummary.join(parts(ctx, id).map { loadPart(it) })
            .let { if (it.startMs == 0L) it.copy(startMs = id.toLongOrNull() ?: 0L) else it }
    }

    // ---- lists of days -----------------------------------------------------------------

    private val records = ConcurrentHashMap<String, Pair<String, DayRecord>>()

    private fun digestFile(ctx: Context, id: String) = File(ctx.noBackupFilesDir, "digests/$id")

    /** Everything a day's digest is made from, so it's made again when any of it changes, or the app does. */
    private fun recipe(ctx: Context, id: String): String = buildString {
        append(BuildInfo.code(ctx))
        fun add(f: File) { append('|'); if (f.exists()) append(f.length()).append('@').append(f.lastModified()) }
        for (p in parts(ctx, id)) { append('/').append(p.name); for (n in listOf(GPS, BARO, JUMPS, MOTION, MOTION_RAW)) add(File(p, n)) }
        add(File(dir(ctx, id), EDITS)); add(File(dir(ctx, id), "pistes.json"))
    }

    /**
     * A day for the lists and the season: its numbers, runs and trails without the track (see [DayDigest]).
     * Worked out once and kept in no_backup/, so only days that changed take time. Blocking.
     */
    fun record(ctx: Context, id: String): DayRecord {
        val app = ctx.applicationContext
        // Today is already in memory.
        if (isRecording(id)) return PisteRepo.day(app, id, TrackingState.state.value.summary ?: SessionSummary.empty(id.toLongOrNull() ?: 0L))
        val key = recipe(app, id)
        records[id]?.let { (k, d) -> if (k == key) return d }
        val f = digestFile(app, id)
        val whole = { load(app, id).track }
        val d = DayDigest.read(f, id, key, whole) ?: heavy {
            val full = PisteRepo.day(app, id, load(app, id, useCache = false))
            // A full phone only means working it out again next time.
            runCatching { DayDigest.write(f, key, full) }
            DayDigest.read(f, id, key, whole) ?: DayDigest.of(full, whole)
        }
        return d.copy(zone = zone(app, id)).also { records[id] = key to it }
    }

    /** One recording, analysed by itself. */
    fun loadPart(dir: File): SessionSummary {
        return SkiAnalyzer.analyze(
            SessionCsv.read(File(dir, GPS), SessionCsv::parseGps),
            SessionCsv.read(File(dir, BARO), SessionCsv::parseBaro),
            SessionCsv.read(File(dir, JUMPS), SessionCsv::parseJumps),
            partMotion(dir),
        )
    }

    private fun partMotion(dir: File): List<MotionSample> =
        SessionCsv.read(File(dir, MOTION_RAW).takeIf { it.exists() } ?: File(dir, MOTION), SessionCsv::parseMotion)

    /** True if the day's turns come from its raw logs. */
    fun motionRebuilt(ctx: Context, id: String): Boolean = parts(ctx, id).any { File(it, MOTION_RAW).exists() }

    /**
     * Works out turns and g-force again from the raw logs, for a day the recorder lost some. Goes into
     * a file of its own, so nothing recorded is touched and [dropRebuilt] undoes it. Blocking; throws
     * if the phone is full or a log can't be read, with the day as it was.
     */
    fun rebuildMotion(ctx: Context, id: String) = heavy {
        val done = ArrayList<Pair<File, File>>()
        try {
            for (p in parts(ctx, id)) {
                val logs = rawIn(p)
                if (logs.isEmpty()) continue
                val m = MotionRebuild.merge(
                    SessionCsv.read(File(p, MOTION), SessionCsv::parseMotion),
                    MotionRebuild.fromRaw(logs.map { f -> { f.inputStream() } }),
                )
                val tmp = File(p, "$MOTION_RAW.tmp")
                done += tmp to File(p, MOTION_RAW)
                tmp.bufferedWriter().use { w ->
                    w.write(SessionCsv.MOTION_HEADER); w.newLine()
                    m.forEach { w.write(SessionCsv.motionLine(it)); w.newLine() }
                }
            }
            for ((tmp, f) in done) if (!tmp.renameTo(f)) throw java.io.IOException("Can't write ${f.name}")
        } finally {
            done.forEach { it.first.delete() }
            cache.remove(id)
        }
    }

    /** Back to the turns as they were recorded. */
    fun dropRebuilt(ctx: Context, id: String) {
        parts(ctx, id).forEach { File(it, MOTION_RAW).delete() }
        cache.remove(id)
    }

    /** The day's motion slices, for shaping the map line. Empty for days recorded before 0.15. */
    fun motion(ctx: Context, id: String): List<MotionSample> =
        parts(ctx, id).flatMap(::partMotion)

    // ---- demo days ---------------------------------------------------------------------
    private const val DEMO_MARK = "demo"

    fun isDemo(ctx: Context, id: String): Boolean = File(dir(ctx, id), DEMO_MARK).exists()

    /** Writes made-up days (see DemoData) as ordinary sessions, marked so they never upload. */
    fun addDemoSeason(ctx: Context, days: Int = 5): Int {
        val zone = java.time.ZoneId.systemDefault()
        val last = java.time.LocalDate.now(zone).minusDays(1).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        var added = 0
        for (d in dev.skitracker.core.DemoData.season(days, last, seed = (System.currentTimeMillis() / 1000 % 10_000).toInt())) {
            val dir = dir(ctx, d.startMs.toString())
            if (dir.exists()) continue
            dir.mkdirs()
            File(dir, GPS).bufferedWriter().use { w ->
                w.write(SessionCsv.GPS_HEADER); w.newLine()
                d.gps.forEach { w.write(SessionCsv.gpsLine(it)); w.newLine() }
            }
            File(dir, BARO).bufferedWriter().use { w ->
                w.write(SessionCsv.BARO_HEADER); w.newLine()
                d.baro.forEach { w.write(SessionCsv.baroLine(it)); w.newLine() }
            }
            File(dir, JUMPS).bufferedWriter().use { w ->
                w.write(SessionCsv.JUMPS_HEADER); w.newLine()
                d.jumps.forEach { w.write(SessionCsv.jumpLine(it)); w.newLine() }
            }
            File(dir, MOTION).bufferedWriter().use { w ->
                w.write(SessionCsv.MOTION_HEADER); w.newLine()
                d.motion.forEach { w.write(SessionCsv.motionLine(it)); w.newLine() }
            }
            File(dir, "pistes.json").writeText(d.pistesJson)
            File(dir, DEMO_MARK).writeText("Made-up day for trying the charts. Never uploaded.\n")
            added++
        }
        return added
    }

    fun removeDemos(ctx: Context): Int {
        val ids = list(ctx).filter { isDemo(ctx, it) }
        ids.forEach { delete(ctx, it) }
        return ids.size
    }

    fun invalidate(id: String) {
        cache.remove(id)
    }

    fun delete(ctx: Context, id: String) {
        cache.remove(id)
        records.remove(id)
        zones.remove(id)
        digestFile(ctx, id).delete()
        File(root(ctx), id).deleteRecursively()
    }

    // ---- times ---------------------------------------------------------------------------

    private fun at(ms: Long, zone: ZoneId?, pattern: String): String =
        DateTimeFormatter.ofPattern(pattern, Locale.getDefault()).format(Instant.ofEpochMilli(ms).atZone(zone ?: ZoneId.systemDefault()))

    /** Times of a day are shown in the zone it was recorded in; without one, in the phone's. */
    fun clock(ms: Long, zone: ZoneId? = null): String = at(ms, zone, "h:mm a")
    fun clockS(ms: Long, zone: ZoneId? = null): String = at(ms, zone, "h:mm:ss a")
    fun shortDay(ms: Long, zone: ZoneId? = null): String = at(ms, zone, "MMM d")
    fun longDay(ms: Long, zone: ZoneId? = null): String = at(ms, zone, "EEEE, MMMM d, yyyy")

    /** Names the zone when it isn't the phone's, so the times can't be mistaken. */
    fun title(startMs: Long, zone: ZoneId? = null): String {
        val i = Instant.ofEpochMilli(startMs)
        val away = zone != null && zone.rules.getOffset(i) != ZoneId.systemDefault().rules.getOffset(i)
        return at(startMs, zone, if (away) "EEE MMM d, yyyy · h:mm a zzz" else "EEE MMM d, yyyy · h:mm a")
    }

    private fun stamp(ms: Long, zone: ZoneId?, pattern: String): String =
        DateTimeFormatter.ofPattern(pattern, Locale.US).format(Instant.ofEpochMilli(ms).atZone(zone ?: ZoneId.systemDefault()))

    // ---- raw logs and exports --------------------------------------------------------------

    /** A raw log switched on during a recording, named by when. The one from the start is [RAW]. */
    fun rawName(ms: Long) = "raw-$ms.bin.gz"
    private val RAW_NAME = Regex("raw(-(\\d+))?\\.bin\\.gz")

    /** The day's raw sensor logs, first to last. */
    fun rawFiles(ctx: Context, id: String): List<File> = parts(ctx, id).flatMap(::rawIn)

    private fun rawIn(part: File): List<File> =
        part.listFiles { f -> f.isFile && f.length() > 0 && RAW_NAME.matches(f.name) }.orEmpty().sortedBy { rawStart(it) }

    /** When a raw log was started. */
    fun rawStart(f: File): Long =
        RAW_NAME.matchEntire(f.name)?.groupValues?.get(2)?.toLongOrNull() ?: f.parentFile!!.name.removePrefix(PART).toLongOrNull() ?: 0L

    /** Where files to share are put. What was shared before and is a day old goes, or raw logs would pile up here too. */
    fun exports(ctx: Context): File {
        val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 86_400_000 }?.forEach { it.delete() }
        return dir
    }

    /** Shareable content:// Uris for the raw logs, named by when each was started, to the second. Blocking. */
    fun exportRaw(ctx: Context, id: String): List<Uri> {
        val dir = exports(ctx)
        val used = HashSet<String>()
        return rawFiles(ctx, id).map { src ->
            val base = "ski-raw-" + stamp(rawStart(src), zone(ctx, id), "yyyy-MM-dd-HHmmss")
            val name = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { used.add(it) }
            val f = File(dir, "$name.bin.gz")
            src.copyTo(f, overwrite = true)
            FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        }
    }

    /** Writes a GPX file to cache/exports and returns a shareable content:// Uri. */
    fun exportGpx(ctx: Context, id: String, s: SessionSummary): Uri {
        val zone = zone(ctx, id)
        val f = File(exports(ctx), "ski-" + stamp(s.startMs, zone, "yyyy-MM-dd-HHmm") + ".gpx")
        f.writeText(Gpx.write(s, title(s.startMs, zone)))
        return FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    }
}
