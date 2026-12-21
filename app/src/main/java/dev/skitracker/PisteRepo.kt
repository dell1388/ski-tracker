package dev.skitracker

import android.content.Context
import dev.skitracker.core.DayRecord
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

    private fun file(ctx: Context, id: String) = File(SessionStore.dir(ctx, id), FILE)

    fun cached(ctx: Context, id: String): List<Piste>? =
        file(ctx, id).takeIf { it.exists() }?.let { runCatching { Overpass.parse(it.readText()) }.getOrNull() }

    /** Blocking network call; run off the main thread. */
    fun fetch(ctx: Context, id: String, s: SessionSummary): Result<List<Piste>> = runCatching {
        val box = Overpass.bbox(s.track) ?: error("No GPS track")
        val body = "data=" + URLEncoder.encode(Overpass.query(box), "UTF-8")
        val conn = (URL(Overpass.ENDPOINT).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 40_000
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("User-Agent", "SkiTracker/0.2 (Android)")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray()) }
            if (conn.responseCode != 200) error("OpenStreetMap answered ${conn.responseCode}")
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val pistes = Overpass.parse(text) // throws on a non-JSON error page, so it isn't cached
            file(ctx, id).writeText(text)
            pistes
        } finally {
            conn.disconnect()
        }
    }

    fun day(ctx: Context, id: String): DayRecord {
        val s = SessionStore.load(ctx, id)
        val text = file(ctx, id).takeIf { it.exists() }?.readText()
        val pistes = text?.let { runCatching { Overpass.parse(it) }.getOrNull() }
        val trails = pistes?.let { TrailMatcher.match(s, it) }
        return DayRecord(id, s, trails, text?.let { Overpass.areaName(it) })
    }

    /** Ski area name from the cached map data, if any. */
    fun area(ctx: Context, id: String): String? =
        file(ctx, id).takeIf { it.exists() }?.let { runCatching { Overpass.areaName(it.readText()) }.getOrNull() }
}
