package dev.skitracker

import android.content.Context
import android.location.LocationManager
import dev.skitracker.core.DayRecord
import dev.skitracker.core.LiftArea
import dev.skitracker.core.Overpass
import dev.skitracker.core.Piste
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.TrailMatcher
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Trail and lift geometry from OpenStreetMap (Overpass API), fetched once per session for the
 * area around its track and cached next to the raw data as pistes.json.
 */
object PisteRepo {
    private const val FILE = "pistes.json"

    /** Lifts around here, kept on the phone so the live state can check for them without signal. */
    private fun liftFile(ctx: Context) = File(ctx.filesDir, "lifts.txt")

    /** The lifts of a preloaded resort, or the last ones saved, if they cover this place. No network. */
    fun liftsAt(ctx: Context, lat: Double, lon: Double): LiftArea? =
        runCatching { ResortStore.all(ctx).firstOrNull { it.resort.contains(lat, lon) }?.resort?.liftArea() }.getOrNull() ?:
        runCatching { LiftArea.parse(liftFile(ctx).readText()) }.getOrNull()?.takeIf { it.covers(lat, lon) }

    /** The saved lifts, or a download of them. Blocking; null without signal. */
    @Synchronized
    fun lifts(ctx: Context, lat: Double, lon: Double): LiftArea? = liftsAt(ctx, lat, lon) ?: runCatching {
        val c = LiftArea.center(lat, lon)
        val area = LiftArea.fromOverpass(c, ask(LiftArea.query(c)))
        val tmp = File(ctx.filesDir, "lifts.tmp")
        tmp.writeText(area.format())
        tmp.renameTo(liftFile(ctx))
        area
    }.getOrNull()

    /** On opening the app: get the lifts around the last known position while there may be wifi. */
    fun prefetchLifts(ctx: Context) {
        runCatching { ResortStore.all(ctx) }
        if (!SetupStatus.read(ctx).preciseLocation) return
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val at = runCatching {
            @Suppress("MissingPermission")
            lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
        }.getOrNull() ?: return
        lifts(ctx, at.latitude, at.longitude)
    }

    private fun file(ctx: Context, id: String) = File(SessionStore.dir(ctx, id), FILE)

    fun cached(ctx: Context, id: String): List<Piste>? =
        file(ctx, id).takeIf { it.exists() }?.let { runCatching { Overpass.parse(it.readText()) }.getOrNull() }

    private fun boxFile(ctx: Context, id: String) = File(SessionStore.dir(ctx, id), "pistes.box")

    /** True if the day has gone past the edge of its saved map, which can happen when it went on after the map was fetched. */
    fun outgrown(ctx: Context, id: String, s: SessionSummary): Boolean {
        val b = runCatching { boxFile(ctx, id).readText().trim().split(',').map { it.toDouble() } }.getOrNull()?.takeIf { it.size == 4 }
            ?: return SessionStore.parts(ctx, id).size > 1
        val t = Overpass.bbox(s.track, 0.0) ?: return false
        return t.south < b[0] || t.west < b[1] || t.north > b[2] || t.east > b[3]
    }

    /** Blocking network call; run off the main thread. [marginM] is how far past the track to ask. */
    fun fetch(ctx: Context, id: String, s: SessionSummary, marginM: Double = 500.0): Result<List<Piste>> = runCatching {
        val box = Overpass.bbox(s.track, marginM) ?: error("No GPS track")
        val exact = Overpass.bbox(s.track, 0.0)!!
        fun keep(text: String, b: Overpass.BBox): List<Piste> {
            val pistes = Overpass.parse(text) // throws on a non-JSON error page, so it isn't cached
            file(ctx, id).writeText(text)
            boxFile(ctx, id).writeText("${b.south},${b.west},${b.north},${b.east}")
            return pistes
        }
        // A preloaded resort needs no signal. An old one only stands in when there is none.
        val whole = ResortStore.all(ctx).firstOrNull { it.resort.contains(exact) }
        if (whole != null && System.currentTimeMillis() - whole.resort.savedMs < 30L * 86_400_000) return@runCatching keep(whole.json, whole.resort.box)
        runCatching { ask(Overpass.query(box)) to box }.getOrElse { e ->
            // Not all of the day was inside it: better than nothing, and "outgrown" asks again next time.
            val part = whole ?: ResortStore.all(ctx).maxByOrNull { r -> s.track.count { r.resort.contains(it.lat, it.lon) } }
                ?.takeIf { r -> s.track.any { r.resort.contains(it.lat, it.lon) } } ?: throw e
            // The day may already have a map from the network that covers more.
            if (cached(ctx, id) != null) throw e
            part.json to part.resort.box
        }.let { (text, b) -> keep(text, b) }
    }

    internal fun ask(query: String, readMs: Int = 40_000, server: String = Overpass.ENDPOINT): String {
        val body = "data=" + URLEncoder.encode(query, "UTF-8")
        val conn = (URL(server).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = readMs
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("User-Agent", "Frostbyte (Android)")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray()) }
            if (conn.responseCode != 200) error("OpenStreetMap answered ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    fun day(ctx: Context, id: String, s: SessionSummary = SessionStore.load(ctx, id)): DayRecord {
        val text = file(ctx, id).takeIf { it.exists() }?.readText()
        val pistes = text?.let { runCatching { Overpass.parse(it) }.getOrNull() }
        val trails = pistes?.let { TrailMatcher.match(s, it) }
        return DayRecord(id, s, trails, text?.let { Overpass.areaName(it) }, SessionStore.zone(ctx, id))
    }

    /** Ski area name from the cached map data, if any. */
    fun area(ctx: Context, id: String): String? =
        file(ctx, id).takeIf { it.exists() }?.let { runCatching { Overpass.areaName(it.readText()) }.getOrNull() }
}
