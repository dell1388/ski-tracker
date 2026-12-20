package dev.skitracker

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import dev.skitracker.core.Gpx
import dev.skitracker.core.SessionCsv
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.SkiAnalyzer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Sessions live in files/sessions/<startMs>/ as raw CSV. Summaries are recomputed from the raw
 * data on load (cheap), so improving the analyzer improves old sessions too.
 */
object SessionStore {
    const val GPS = "gps.csv"
    const val BARO = "baro.csv"
    const val JUMPS = "jumps.csv"

    private val cache = ConcurrentHashMap<String, SessionSummary>()

    private fun root(ctx: Context) = File(ctx.filesDir, "sessions").apply { mkdirs() }

    fun dir(ctx: Context, id: String): File = File(root(ctx), id)

    fun newSessionDir(ctx: Context, startMs: Long): File =
        File(root(ctx), startMs.toString()).apply { mkdirs() }

    /** Newest first. */
    fun list(ctx: Context): List<String> =
        root(ctx).listFiles { f -> f.isDirectory }?.map { it.name }?.sortedDescending() ?: emptyList()

    fun load(ctx: Context, id: String, useCache: Boolean = true): SessionSummary {
        if (useCache) cache[id]?.let { return it }
        val dir = File(root(ctx), id)
        fun <T> read(name: String, parse: (Sequence<String>) -> List<T>): List<T> =
            File(dir, name).takeIf { it.exists() }?.useLines { parse(it) } ?: emptyList()
        val s = SkiAnalyzer.analyze(
            read(GPS, SessionCsv::parseGps),
            read(BARO, SessionCsv::parseBaro),
            read(JUMPS, SessionCsv::parseJumps),
        ).let { if (it.startMs == 0L) it.copy(startMs = id.toLongOrNull() ?: 0L) else it }
        cache[id] = s
        return s
    }

    fun delete(ctx: Context, id: String) {
        cache.remove(id)
        File(root(ctx), id).deleteRecursively()
    }

    fun title(startMs: Long): String =
        SimpleDateFormat("EEE MMM d, yyyy · h:mm a", Locale.getDefault()).format(Date(startMs))

    /** Writes a GPX file to cache/exports and returns a shareable content:// Uri. */
    fun exportGpx(ctx: Context, s: SessionSummary): Uri {
        val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        val name = "ski-" + SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.US).format(Date(s.startMs)) + ".gpx"
        val f = File(dir, name)
        f.writeText(Gpx.write(s, title(s.startMs)))
        return FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    }
}
