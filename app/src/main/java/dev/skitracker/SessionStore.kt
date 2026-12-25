package dev.skitracker

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import dev.skitracker.core.Edit
import dev.skitracker.core.Edits
import dev.skitracker.core.Gpx
import dev.skitracker.core.MotionSample
import dev.skitracker.core.SessionCsv
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.SkiAnalyzer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Days live in files/sessions/<startMs>/ as raw CSV. Recording again the same day goes into its own
 * folder inside that one (part-<startMs>/), so it can't damage what's there, and is joined on load. Summaries are recomputed from the raw
 * data on load (cheap), so improving the analyzer improves old sessions too.
 */
object SessionStore {
    const val GPS = "gps.csv"
    const val BARO = "baro.csv"
    const val JUMPS = "jumps.csv"
    const val MOTION = "motion.csv"
    const val RAW = "raw.bin.gz"

    private val cache = ConcurrentHashMap<String, SessionSummary>()

    private fun root(ctx: Context) = File(ctx.filesDir, "sessions").apply { mkdirs() }

    fun dir(ctx: Context, id: String): File = File(root(ctx), id)

    private const val PART = "part-"

    /** The day a recording started at [ms] would continue: the latest one from the same date. */
    fun dayFor(ctx: Context, ms: Long): String? {
        val zone = java.time.ZoneId.systemDefault()
        fun date(t: Long) = java.time.Instant.ofEpochMilli(t).atZone(zone).toLocalDate()
        return list(ctx).firstOrNull { id -> id.toLongOrNull()?.let { date(it) == date(ms) } == true && !isDemo(ctx, id) }
    }

    /** Makes the folder for a new recording: a new day, or one more part of today. Returns the day's id and the folder. */
    fun newRecording(ctx: Context, startMs: Long): Pair<String, File> {
        val id = dayFor(ctx, startMs)
        val dir = if (id == null) dir(ctx, startMs.toString()) else File(dir(ctx, id), PART + startMs)
        dir.mkdirs()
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

    fun saveEdits(ctx: Context, id: String, edits: List<Edit>) {
        val f = File(dir(ctx, id), EDITS)
        if (edits.isEmpty()) f.delete() else {
            // Never half a file: the old fixes stay until the new ones are written.
            val tmp = File(f.path + ".tmp")
            tmp.writeText(Edits.format(edits))
            if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
        }
        cache.remove(id)
    }

    /** The day with its hand fixes applied. */
    fun load(ctx: Context, id: String, useCache: Boolean = true): SessionSummary {
        if (useCache) cache[id]?.let { return it }
        val e = edits(ctx, id)
        val s = loadUnedited(ctx, id).let { if (e.isEmpty()) it else Edits.apply(it, e) }
        if (!isRecording(id)) cache[id] = s
        return s
    }

    /** The day as the analyzer sees it, without hand fixes. */
    fun loadUnedited(ctx: Context, id: String): SessionSummary =
        SessionSummary.join(parts(ctx, id).map { loadPart(it) })
            .let { if (it.startMs == 0L) it.copy(startMs = id.toLongOrNull() ?: 0L) else it }

    /** One recording, analysed by itself. */
    fun loadPart(dir: File): SessionSummary {
        fun <T> read(name: String, parse: (Sequence<String>) -> List<T>): List<T> =
            File(dir, name).takeIf { it.exists() }?.useLines { parse(it) } ?: emptyList()
        return SkiAnalyzer.analyze(
            read(GPS, SessionCsv::parseGps),
            read(BARO, SessionCsv::parseBaro),
            read(JUMPS, SessionCsv::parseJumps),
            read(MOTION, SessionCsv::parseMotion),
        )
    }

    /** The day's motion slices, for shaping the map line. Empty for days recorded before 0.15. */
    fun motion(ctx: Context, id: String): List<MotionSample> =
        parts(ctx, id).flatMap { p -> File(p, MOTION).takeIf { it.exists() }?.useLines { SessionCsv.parseMotion(it) } ?: emptyList() }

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
        File(root(ctx), id).deleteRecursively()
    }

    fun clock(ms: Long): String = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(ms))

    fun shortDay(ms: Long): String = SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(ms))

    fun title(startMs: Long): String =
        SimpleDateFormat("EEE MMM d, yyyy · h:mm a", Locale.getDefault()).format(Date(startMs))

    /** The day's raw sensor logs, one per recording made with raw logging on. */
    fun rawFiles(ctx: Context, id: String): List<File> = parts(ctx, id).map { File(it, RAW) }.filter { it.exists() && it.length() > 0 }

    /** Shareable content:// Uris for the raw logs, named by when each recording started. */
    fun exportRaw(ctx: Context, id: String): List<Uri> = rawFiles(ctx, id).map { src ->
        val startMs = src.parentFile!!.name.removePrefix(PART).toLongOrNull() ?: 0L
        val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        val f = File(dir, "ski-raw-" + SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.US).format(Date(startMs)) + ".bin.gz")
        src.copyTo(f, overwrite = true)
        FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    }

    /** Writes a GPX file to cache/exports and returns a shareable content:// Uri. */
    fun exportGpx(ctx: Context, s: SessionSummary): Uri {
        val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        val name = "ski-" + SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.US).format(Date(s.startMs)) + ".gpx"
        val f = File(dir, name)
        f.writeText(Gpx.write(s, title(s.startMs)))
        return FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    }
}
