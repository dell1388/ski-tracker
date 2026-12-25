package dev.skitracker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.LocationManager
import dev.skitracker.core.Geo
import dev.skitracker.core.Grade
import dev.skitracker.core.NothingThere
import dev.skitracker.core.Overpass
import dev.skitracker.core.PisteKind
import dev.skitracker.core.Resort
import dev.skitracker.core.ResortHit
import dev.skitracker.core.ResortSearch
import dev.skitracker.core.Slope
import dev.skitracker.core.Terrain
import dev.skitracker.core.TileId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/** A saved resort's line, ready to draw. */
internal class MapPiste(val name: String?, val lift: Boolean, val grade: Grade, val line: MapLine)

internal class SavedResort(val file: File, val resort: Resort, /** Terrain tiles on the phone. */ val tilesDone: Int, val bytes: Long) {
    val complete get() = tilesDone >= resort.tiles.size
    val json: String get() = file.readText()
    /** Lifts first, then long trails, so their names win the room. */
    val lines: List<MapPiste> by lazy {
        resort.pistes.map { p ->
            MapPiste(
                p.name, p.kind == PisteKind.LIFT, Grade.of(p.detail),
                MapLine(DoubleArray(p.lats.size) { Mercator.x(p.lons[it], 0.0) }, DoubleArray(p.lats.size) { Mercator.y(p.lats[it], 0.0) }),
            )
        }.sortedWith(compareBy({ !it.lift }, { -it.line.length }))
    }
}

/**
 * Resorts preloaded for days without signal: lifts and trails from OpenStreetMap, and a terrain and
 * steepness map made on the phone from open elevation tiles. (OpenTopoMap and OpenSnowMap don't want
 * apps to download their tiles ahead, so those two stay "kept once looked at".)
 *
 * Lives in no_backup: it can always be downloaded again, and shouldn't crowd ski days out of
 * Android's own backup.
 */
internal object ResortStore {
    /** What the preload is doing. [error] stays until the next try. */
    data class Job(val name: String, val step: String, val done: Int = 0, val total: Int = 0, val running: Boolean = true, val error: String? = null, val retry: ResortHit? = null)

    private val _saved = MutableStateFlow<List<SavedResort>?>(null)
    val saved: StateFlow<List<SavedResort>?> = _saved.asStateFlow()
    private val _job = MutableStateFlow<Job?>(null)
    val job: StateFlow<Job?> = _job.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun dir(ctx: Context) = File(ctx.noBackupFilesDir, "resorts").apply { mkdirs() }

    /** Saved resorts. Reads them from the phone the first time. */
    @Synchronized
    fun all(ctx: Context): List<SavedResort> = _saved.value ?: reload(ctx)

    @Synchronized
    private fun reload(ctx: Context): List<SavedResort> {
        val before = _saved.value.orEmpty().associateBy { it.file.path }
        val list = dir(ctx).listFiles { f -> f.name.endsWith(".json") }.orEmpty().mapNotNull { f ->
            val r = before[f.path]?.resort?.takeIf { it.savedMs == f.lastModified() } ?: runCatching { Resort.parse(f.readText()) }.getOrNull() ?: return@mapNotNull null
            measure(ctx, f, r)
        }.sortedByDescending { it.resort.savedMs }
        _saved.value = list
        Tiles.version.value++
        return list
    }

    private fun measure(ctx: Context, f: File, r: Resort): SavedResort {
        var n = 0; var bytes = f.length()
        for (t in r.tiles) {
            val a = Tiles.preloaded(ctx, Tiles.Layer.TERRAIN, t); val b = Tiles.preloaded(ctx, Tiles.Layer.SLOPE, t)
            if (a.exists() && b.exists()) n++
            bytes += a.length() + b.length()
        }
        return SavedResort(f, r, n, bytes)
    }

    /** The saved resort around a place, without touching the disk; null until [all] has run once. */
    fun around(lat: Double, lon: Double): SavedResort? = _saved.value?.firstOrNull { it.resort.contains(lat, lon) }

    /** Places to preload. Asks both searches at once; fails only if neither answered. */
    suspend fun search(ctx: Context, text: String): Result<List<ResortHit>> = coroutineScope {
        val areas = async(Dispatchers.IO) { runCatching { ResortSearch.fromOverpass(PisteRepo.ask(ResortSearch.query(text), 30_000)) } }
        val places = async(Dispatchers.IO) { runCatching { ResortSearch.fromNominatim(get(ResortSearch.nominatimUrl(text)).decodeToString()) } }
        val p = places.await(); val a = areas.await()
        if (p.isFailure && a.isFailure) Result.failure(p.exceptionOrNull()!!)
        else Result.success(ResortSearch.merge(a.getOrDefault(emptyList()), p.getOrDefault(emptyList())))
    }

    /** Saves the resort at [hit]. Goes on if the screen is left, as long as Android keeps the app alive. */
    fun save(ctx: Context, hit: ResortHit) = start(ctx.applicationContext, hit.name, hit) { app ->
        _job.value = Job(hit.name, "Getting lifts and trails…")
        // Two tries at the main server, then a public mirror of it.
        val q = Resort.query(hit)
        var resort: Resort? = null
        var why: Throwable? = null
        for (server in listOf(Overpass.ENDPOINT, Overpass.ENDPOINT, Overpass.MIRROR)) {
            val r = runCatching { Resort.build(hit, PisteRepo.ask(q, 70_000, server), System.currentTimeMillis()) }
            resort = r.getOrNull()
            if (resort != null) break
            why = r.exceptionOrNull()
            if (why is java.net.UnknownHostException || why is NothingThere) break
        }
        val r = resort ?: throw why!!
        // Take the place of an earlier save of the same resort.
        val old = all(app).firstOrNull { Geo.distanceM(it.resort.lat, it.resort.lon, r.lat, r.lon) < 3_000 }
        val f = old?.file ?: File(dir(app), "${r.savedMs}.json")
        val tmp = File(f.path + ".part")
        tmp.writeText(r.toJson())
        check(tmp.renameTo(f)) { "Couldn't save it" }
        f.setLastModified(r.savedMs)
        reload(app)
        terrain(app, r)
    }

    /** Gets the terrain tiles still missing. */
    fun finish(ctx: Context, s: SavedResort) = start(ctx.applicationContext, s.resort.name) { terrain(it, s.resort) }

    private fun start(app: Context, name: String, hit: ResortHit? = null, work: suspend (Context) -> Unit) {
        synchronized(this) {
            if (_job.value?.running == true) return
            _job.value = Job(name, "Starting…")
        }
        scope.launch {
            val e = runCatching {
                check(app.filesDir.usableSpace > MIN_FREE) { "The phone is nearly full" }
                work(app)
            }.exceptionOrNull()
            runCatching { reload(app) }
            _job.value = e?.let { Job(name, "", running = false, error = reason(it), retry = hit.takeIf { _ -> it !is Unfinished }) }
        }
    }

    private suspend fun terrain(ctx: Context, r: Resort) = coroutineScope {
        val todo = r.tiles.filter { !Tiles.preloaded(ctx, Tiles.Layer.TERRAIN, it).exists() || !Tiles.preloaded(ctx, Tiles.Layer.SLOPE, it).exists() }
        val done = AtomicInteger(r.tiles.size - todo.size); val failed = AtomicInteger(); val next = AtomicInteger()
        _job.value = Job(r.name, "Getting the map…", done.get(), r.tiles.size)
        List(4) {
            async(Dispatchers.IO) {
                while (true) {
                    val t = todo.getOrNull(next.getAndIncrement()) ?: break
                    // Signal gone: stop, keeping what's there, instead of failing hundreds of times.
                    if (failed.get() >= 8) break
                    val ok = (1..3).any { n -> if (n > 1) Thread.sleep(700L * n); runCatching { tile(ctx, t) }.isSuccess }
                    if (ok) _job.value = Job(r.name, "Getting the map…", done.incrementAndGet(), r.tiles.size) else failed.incrementAndGet()
                }
            }
        }.awaitAll()
        if (done.get() < r.tiles.size) throw Unfinished()
    }

    private fun tile(ctx: Context, t: TileId) {
        val png = get(Slope.TERRARIUM.format(t.z, t.x, t.y))
        val elev = BitmapFactory.decodeByteArray(png, 0, png.size) ?: error("bad tile")
        val n = elev.width
        val px = IntArray(n * n).also { elev.getPixels(it, 0, n, 0, 0, n, n) }
        write(Tiles.preloaded(ctx, Tiles.Layer.SLOPE, t), Slope.shade(px, n, t.z, t.y), n, Bitmap.CompressFormat.PNG)
        @Suppress("DEPRECATION") // the replacement needs Android 11
        write(Tiles.preloaded(ctx, Tiles.Layer.TERRAIN, t), Terrain.shade(px, n, t.z, t.y), n, Bitmap.CompressFormat.WEBP)
        Tiles.arrived(ctx, t)
    }

    private fun write(f: File, argb: IntArray, n: Int, format: Bitmap.CompressFormat) {
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".part")
        val whole = tmp.outputStream().use { Bitmap.createBitmap(argb, n, n, Bitmap.Config.ARGB_8888).compress(format, 85, it) }
        check(whole && tmp.renameTo(f)) { "Couldn't save the map" }
    }

    @Synchronized
    fun remove(ctx: Context, s: SavedResort) {
        val keep = all(ctx).filter { it.file != s.file }.flatMap { it.resort.tiles }.toSet()
        s.file.delete()
        for (t in s.resort.tiles) if (t !in keep) for (l in listOf(Tiles.Layer.TERRAIN, Tiles.Layer.SLOPE)) Tiles.preloaded(ctx, l, t).delete()
        Tiles.forget()
        reload(ctx)
    }

    fun clearError() { if (_job.value?.running == false) _job.value = null }

    /** How far away the phone last knew it was, to tell two places with the same name apart. */
    fun distanceTo(ctx: Context, h: ResortHit): Double? {
        if (!SetupStatus.read(ctx).preciseLocation) return null
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        @Suppress("MissingPermission")
        val at = runCatching { lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time } }.getOrNull() ?: return null
        return Geo.distanceM(at.latitude, at.longitude, h.lat, h.lon)
    }

    fun reason(e: Throwable): String = when (e) {
        is java.net.UnknownHostException, is java.net.ConnectException, is java.net.NoRouteToHostException -> "No internet connection"
        is java.net.SocketTimeoutException -> "The map server took too long"
        else -> e.message?.takeIf { it.length < 120 } ?: "Something went wrong"
    }

    private fun get(url: String): ByteArray {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 30_000
            setRequestProperty("User-Agent", "Frostbyte/${BuildInfo.VERSION} (Android; personal ski log)")
        }
        try {
            if (c.responseCode != 200) error("${URL(url).host} answered ${c.responseCode}")
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }

    /** The resort itself is saved; "Finish map" gets the rest. */
    private class Unfinished : Exception("Lifts and trails are saved, but part of the map is missing")

    private const val MIN_FREE = 500L * 1024 * 1024
}
