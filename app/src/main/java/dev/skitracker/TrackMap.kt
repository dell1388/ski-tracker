package dev.skitracker

import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.skitracker.core.Grade
import dev.skitracker.core.Leg
import dev.skitracker.core.LegType
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.TileId
import dev.skitracker.core.TrackPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.tan

/** Web Mercator, 256 px tiles. */
internal object Mercator {
    fun x(lon: Double, z: Double) = (lon + 180.0) / 360.0 * 256.0 * 2.0.pow(z)
    fun y(lat: Double, z: Double): Double {
        val r = Math.toRadians(lat.coerceIn(-85.0, 85.0))
        return (1 - ln(tan(r) + 1 / cos(r)) / PI) / 2 * 256.0 * 2.0.pow(z)
    }
    fun lon(x: Double, z: Double) = x / (256.0 * 2.0.pow(z)) * 360.0 - 180.0
    fun lat(y: Double, z: Double): Double {
        val n = PI - 2 * PI * y / (256.0 * 2.0.pow(z))
        return Math.toDegrees(kotlin.math.atan(kotlin.math.sinh(n)))
    }
}

/**
 * Map tiles, kept on the phone once fetched (files/tiles), so a mountain you've looked at works
 * offline. OpenTopoMap for terrain (contours, hill shading), OpenSnowMap for pistes on top.
 */
internal object Tiles {
    enum class Layer(val dir: String, val url: String, val maxZoom: Int) {
        TOPO("topo", "https://tile.opentopomap.org/%d/%d/%d.png", 17),
        /** Steepness shading made on the phone from Terrarium elevation tiles. */
        SLOPE("slope", dev.skitracker.core.Slope.TERRARIUM, dev.skitracker.core.Slope.MAX_ZOOM),
        PISTES("pistes", "https://tiles.opensnowmap.org/pistes/%d/%d/%d.png", 18),
        /** Our own plain map, only there for preloaded resorts ([ResortStore]). Stands in for missing topo tiles. */
        TERRAIN("terrain", "", dev.skitracker.core.Slope.MAX_ZOOM),
    }

    const val ATTRIBUTION = "© OpenStreetMap · OpenTopoMap · OpenSnowMap · Mapzen terrain"

    /** Bumped whenever a tile arrives, so maps redraw. */
    val version = MutableStateFlow(0)
    private val mem = LruCache<String, ImageBitmap>(160)
    private val pending: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(4)
    /** Reading from the phone doesn't queue behind downloads that are waiting for a signal. */
    private val disk = Semaphore(4)
    private val absent = ConcurrentHashMap<String, Long>()

    /** Where a preloaded tile is kept. */
    fun preloaded(ctx: Context, layer: Layer, t: TileId) = File(ctx.noBackupFilesDir, "tiles/${layer.dir}/${t.z}/${t.x}/${t.y}.img")

    /** A preloaded tile has just been written. */
    fun arrived(ctx: Context, t: TileId) {
        for (l in listOf(Layer.TERRAIN, Layer.SLOPE)) failedAt.remove("${l.dir}/${t.z}/${t.x}/${t.y}")
        for (l in listOf(Layer.TERRAIN, Layer.SLOPE)) absent.remove("${l.dir}/${t.z}/${t.x}/${t.y}")
        version.value++
    }

    /** Preloaded tiles were deleted: don't go on showing them. */
    fun forget() { mem.evictAll(); version.value++ }

    /** The tile, or null while it's being fetched or can't be had. [fetch] false: only if it's on the phone. */
    fun get(ctx: Context, layer: Layer, z: Int, x: Int, y: Int, fetch: Boolean = true): ImageBitmap? {
        val n = 1 shl z
        if (y < 0 || y >= n) return null
        val xx = ((x % n) + n) % n
        val key = "${layer.dir}/$z/$xx/$y"
        mem.get(key)?.let { return it }
        // Every arrival redraws the map, so a tile that can't be had must not start another round.
        val web = fetch && layer != Layer.TERRAIN
        val now = System.currentTimeMillis()
        if ((absent[key] ?: 0L) > now - 60_000 && (!web || (failedAt[key] ?: 0L) > now - 60_000)) return null
        if (pending.add(key)) scope.launch {
            try {
                val app = ctx.applicationContext
                val f = File(app.filesDir, "tiles/$key.png")
                val here = f.takeIf { it.exists() } ?: preloaded(app, layer, TileId(z, xx, y)).takeIf { it.exists() }
                val img = if (here != null) disk.withPermit { BitmapFactory.decodeFile(here.path)?.asImageBitmap() } else null
                if (img != null) mem.put(key, img)
                else {
                    absent[key] = System.currentTimeMillis()
                    if (web) {
                        val got = gate.withPermit { download(f, layer, z, xx, y) }
                        if (got != null) mem.put(key, got) else failedAt[key] = System.currentTimeMillis()
                    }
                }
            } finally {
                pending.remove(key)
                version.value++
            }
        }
        return null
    }

    private fun download(f: File, layer: Layer, z: Int, x: Int, y: Int): ImageBitmap? = runCatching {
        val c = (URL(layer.url.format(z, x, y)).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 20_000
            setRequestProperty("User-Agent", "Frostbyte (Android; personal ski log)")
        }
        try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode}")
            val bytes = c.inputStream.use { it.readBytes() }
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".part")
            if (layer == Layer.SLOPE) {
                // Elevation in, steepness shading out; only the shading is kept.
                val elev = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("bad tile")
                val n = elev.width
                val px = IntArray(n * n).also { elev.getPixels(it, 0, n, 0, 0, n, n) }
                val shaded = android.graphics.Bitmap.createBitmap(dev.skitracker.core.Slope.shade(px, n, z, y), n, n, android.graphics.Bitmap.Config.ARGB_8888)
                tmp.outputStream().use { shaded.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            } else tmp.writeBytes(bytes)
            tmp.renameTo(f)
        } finally { c.disconnect() }
        BitmapFactory.decodeFile(f.path)?.asImageBitmap()
    }.getOrNull()

    /** A piece of a coarser tile on the phone that shows the same ground as z/x/y, up to 4 zooms out. */
    fun coarser(ctx: Context, layer: Layer, z: Int, x: Int, y: Int): Triple<ImageBitmap, IntOffset, IntSize>? {
        for (k in maxOf(0, z - layer.maxZoom)..4) {
            if (z - k < 1) return null
            if (k == 0 && layer != Layer.TERRAIN) continue // that one was just asked for
            val img = get(ctx, layer, z - k, x shr k, y shr k, fetch = false) ?: continue
            val part = img.width shr k
            return Triple(img, IntOffset((x and ((1 shl k) - 1)) * part, (y and ((1 shl k) - 1)) * part), IntSize(part, part))
        }
        return null
    }
}

/** A line ready to draw: Web Mercator at zoom 0, so any zoom is one multiplication. */
internal class MapLine(val x: DoubleArray, val y: DoubleArray) {
    val west = x.min(); val east = x.max(); val north = y.min(); val south = y.max()
    val length: Double = (1 until x.size).sumOf { kotlin.math.hypot(x[it] - x[it - 1], y[it] - y[it - 1]) }
}

/** The last few days' lines, so scrolling a map off and back on doesn't work them out again. */
private val lineCache = LruCache<Int, Pair<SessionSummary, Map<Leg, MapLine>>>(3)

/**
 * Each run's line at 5 points a second: every GPS fix, with the curve between fixes filled in
 * from the motion sensors ([dev.skitracker.core.TrackFill]). Drawing only; stats use the fixes.
 */
internal fun downhillLines(ctx: Context, id: String?, s: SessionSummary): Map<Leg, MapLine> {
    val motion = id?.let { runCatching { SessionStore.motion(ctx, it) }.getOrNull() } ?: emptyList()
    val mt = LongArray(motion.size) { motion[it].tMs }
    fun at(t: Long) = mt.binarySearch(t).let { if (it < 0) -it - 1 else it }
    return s.runs.associateWith { leg ->
        val fixes = s.track.filter { it.tMs in leg.startMs..leg.endMs }
        val part = motion.subList(at(leg.startMs - 5_000), at(leg.endMs + 5_000))
        val p = dev.skitracker.core.TrackFill.fill(fixes, part)
        MapLine(DoubleArray(p.size) { Mercator.x(p.lon[it], 0.0) }, DoubleArray(p.size) { Mercator.y(p.lat[it], 0.0) })
    }
}

/**
 * The day's track on a topo map: runs blue and numbered, lifts amber dashed, wipeouts a red cross. Pinch with two
 * fingers to zoom and pan (one finger still scrolls the page), double-tap to fit again.
 * [highlight] picks out one leg and fits the map to it; [focus] fits it to a stretch of time;
 * [marker] draws a dot (replay).
 */
@Composable
fun TrackMap(s: SessionSummary, id: String? = null, highlight: Leg? = null, marker: TrackPoint? = null, title: String = "Map", focus: LongRange? = null) {
    val ctx = LocalContext.current
    val tilesOn = remember { Settings.mapTiles(ctx) }
    val slopeOn = remember { Settings.slopeShading(ctx) }
    val tileVersion by Tiles.version.collectAsState()
    val pts = remember(s) {
        val step = maxOf(1, s.track.size / 2000)
        s.track.filterIndexed { i, _ -> i % step == 0 }
    }
    if (pts.size < 2) return
    // Lifts and everything else stay thinned; only downhill gets the dense line.
    val runLines by produceState<Map<Leg, MapLine>>(emptyMap(), s, id) {
        val key = System.identityHashCode(s)
        value = lineCache.get(key)?.takeIf { it.first === s }?.second
            ?: withContext(Dispatchers.Default) { downhillLines(ctx, id, s) }.also { lineCache.put(key, s to it) }
    }
    val runs = remember(s) { s.legs.filter { it.type == LegType.RUN } }
    val falls = remember(s, highlight) { (highlight?.let { s.wipeoutsIn(it) } ?: s.wipeouts).mapNotNull { pointAt(s, it.tMs) } }
    val fitPts = remember(pts, highlight, focus) {
        focus?.let { f -> dev.skitracker.core.Insights.thin(s.track.filter { it.tMs in f }, 1000) { it.lat }.takeIf { it.size >= 2 } } ?: highlight?.let { h -> pts.filter { it.tMs in h.startMs..h.endMs }.takeIf { it.size >= 2 } } ?: pts
    }
    // By day, not by summary: today's grows every half minute and shouldn't jump back.
    var zoomDelta by remember(id ?: s, highlight, focus) { mutableStateOf(0.0) }
    var center by remember(id ?: s, highlight, focus) { mutableStateOf<Pair<Double, Double>?>(null) } // lat, lon
    val view = remember { FloatArray(3) } // last fit zoom, width, height

    ChartCard(title, "${runs.size} runs") {
        Canvas(
            Modifier.fillMaxWidth().aspectRatio(1.1f).clipToBounds()
                .pointerInput(s, highlight, focus) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        do {
                            val ev = awaitPointerEvent()
                            if (ev.changes.count { it.pressed } >= 2) {
                                val zc = ev.calculateZoom()
                                val pan = ev.calculatePan()
                                val eff = view[0] + zoomDelta
                                val c = center ?: run {
                                    val la = (fitPts.minOf { it.lat } + fitPts.maxOf { it.lat }) / 2
                                    val lo = (fitPts.minOf { it.lon } + fitPts.maxOf { it.lon }) / 2
                                    la to lo
                                }
                                val cx = Mercator.x(c.second, eff) - pan.x
                                val cy = Mercator.y(c.first, eff) - pan.y
                                center = Mercator.lat(cy, eff) to Mercator.lon(cx, eff)
                                if (zc > 0f) zoomDelta = (zoomDelta + log2(zc.toDouble())).coerceIn(-3.0, 6.0)
                                ev.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        } while (ev.changes.any { it.pressed })
                    }
                }
                .pointerInput(s, highlight, focus) { detectTapGestures(onDoubleTap = { zoomDelta = 0.0; center = null }) },
        ) {
            tileVersion // redraw when tiles arrive
            val w = size.width.toDouble(); val h = size.height.toDouble()
            val pad = 18.dp.toPx()
            // Zoom that fits the points, at z = 0 units.
            val spanX = Mercator.x(fitPts.maxOf { it.lon }, 0.0) - Mercator.x(fitPts.minOf { it.lon }, 0.0)
            val spanY = Mercator.y(fitPts.minOf { it.lat }, 0.0) - Mercator.y(fitPts.maxOf { it.lat }, 0.0)
            val fit = min(log2((w - 2 * pad) / spanX.coerceAtLeast(1e-9)), log2((h - 2 * pad) / spanY.coerceAtLeast(1e-9))).coerceAtMost(18.0)
            view[0] = fit.toFloat(); view[1] = w.toFloat(); view[2] = h.toFloat()
            val eff = fit + zoomDelta
            val c = center ?: ((fitPts.minOf { it.lat } + fitPts.maxOf { it.lat }) / 2 to (fitPts.minOf { it.lon } + fitPts.maxOf { it.lon }) / 2)
            val cx = Mercator.x(c.second, eff); val cy = Mercator.y(c.first, eff)
            fun o(lat: Double, lon: Double) = Offset((w / 2 + Mercator.x(lon, eff) - cx).toFloat(), (h / 2 + Mercator.y(lat, eff) - cy).toFloat())

            if (tilesOn) drawTiles(ctx, c, eff, slopeOn)

            fun draw(from: Long, to: Long, color: Color, width: Float, dashed: Boolean = false) {
                val first = pts.indexOfFirst { it.tMs >= from }
                val last = pts.indexOfLast { it.tMs <= to }
                if (first < 0 || last < first) return
                val seg = pts.subList(maxOf(0, first - 1), minOf(pts.size, last + 2))
                if (seg.size < 2) return
                val p = Path().apply {
                    val a = o(seg[0].lat, seg[0].lon); moveTo(a.x, a.y)
                    for (q in seg.drop(1)) o(q.lat, q.lon).let { lineTo(it.x, it.y) }
                }
                drawPath(p, color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round,
                    pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(10f, 8f)) else null))
            }
            fun drawLine(l: MapLine, color: Color, width: Float) {
                if (l.x.size < 2) return
                val k = 2.0.pow(eff)
                val p = Path()
                var px = Float.NaN; var py = Float.NaN
                for (i in l.x.indices) {
                    val x = (w / 2 + l.x[i] * k - cx).toFloat(); val y = (h / 2 + l.y[i] * k - cy).toFloat()
                    if (i == 0) p.moveTo(x, y)
                    // Points closer than a pixel add nothing but drawing time.
                    else if (i == l.x.size - 1 || kotlin.math.abs(x - px) + kotlin.math.abs(y - py) >= 1.5f) p.lineTo(x, y)
                    else continue
                    px = x; py = y
                }
                drawPath(p, color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            // Between legs: standing, walking, lunch.
            var since = pts.first().tMs
            for (leg in s.legs) {
                if (leg.startMs > since) draw(since, leg.startMs, Palette.other.copy(alpha = 0.7f), 1.dp.toPx())
                since = maxOf(since, leg.endMs)
            }
            if (pts.last().tMs > since) draw(since, pts.last().tMs, Palette.other.copy(alpha = 0.7f), 1.dp.toPx())
            for (leg in s.legs) {
                val dim = highlight != null && leg != highlight
                when (leg.type) {
                    LegType.RUN -> {
                        val color = if (dim) Palette.run.copy(alpha = 0.3f) else Palette.run
                        runLines[leg]?.let { drawLine(it, color, 3.dp.toPx()) } ?: draw(leg.startMs, leg.endMs, color, 3.dp.toPx())
                    }
                    else -> draw(leg.startMs, leg.endMs, if (dim) Palette.lift.copy(alpha = 0.3f) else Palette.lift, 2.dp.toPx(), dashed = true)
                }
            }
            val text = android.graphics.Paint().apply { isAntiAlias = true; color = Color.White.toArgb(); textAlign = android.graphics.Paint.Align.CENTER; textSize = 10.dp.toPx(); isFakeBoldText = true }
            if (highlight == null && marker == null) {
                runs.forEachIndexed { i, leg ->
                    pts.firstOrNull { it.tMs >= leg.startMs }?.let {
                        val p = o(it.lat, it.lon)
                        drawCircle(Palette.bg, 8.dp.toPx(), p)
                        drawContext.canvas.nativeCanvas.drawText("${i + 1}", p.x, p.y + 3.5.dp.toPx(), text)
                    }
                }
            }
            for (f in falls) wipeoutMark(o(f.lat, f.lon))
            marker?.let {
                val p = o(it.lat, it.lon)
                drawCircle(Color.White, 8.dp.toPx(), p)
                drawCircle(Palette.warn, 5.5.dp.toPx(), p)
            }
            if (tilesOn) {
                val a = android.graphics.Paint().apply { isAntiAlias = true; color = Palette.muted.toArgb(); textAlign = android.graphics.Paint.Align.RIGHT; textSize = 8.dp.toPx() }
                drawContext.canvas.nativeCanvas.drawText(Tiles.ATTRIBUTION, size.width - 4.dp.toPx(), size.height - 4.dp.toPx(), a)
            }
        }
        if (tilesOn && slopeOn) SlopeKey()
    }
}

private val grayFilter = androidx.compose.ui.graphics.ColorFilter.colorMatrix(androidx.compose.ui.graphics.ColorMatrix().apply { setToSaturation(0f) })

/**
 * Map tiles for a view centred on [c] (lat, lon) at zoom [eff]. [gray] keeps them quiet under a coloured map.
 * In a preloaded resort the trails and lifts are drawn from its own data, and our terrain map stands in
 * wherever a topo tile isn't on the phone. [offline]: only what was preloaded.
 */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawTiles(ctx: Context, c: Pair<Double, Double>, eff: Double, slope: Boolean = true, gray: Boolean = false, offline: Boolean = false) {
    val w = size.width.toDouble(); val h = size.height.toDouble()
    val resort = ResortStore.around(c.first, c.second)
    for (layer in Tiles.Layer.entries) {
        if (layer == Tiles.Layer.TERRAIN || layer == Tiles.Layer.SLOPE && !slope || layer == Tiles.Layer.PISTES && resort != null) continue
        val z = floor(eff).toInt().coerceIn(1, layer.maxZoom)
        val scale = 2.0.pow(eff - z)
        val czx = Mercator.x(c.second, z.toDouble()); val czy = Mercator.y(c.first, z.toDouble())
        val x0 = floor((czx - w / 2 / scale) / 256).toInt(); val x1 = floor((czx + w / 2 / scale) / 256).toInt()
        val y0 = floor((czy - h / 2 / scale) / 256).toInt(); val y1 = floor((czy + h / 2 / scale) / 256).toInt()
        if ((x1 - x0 + 1) * (y1 - y0 + 1) > 40) continue
        val tilePx = (256 * scale).toFloat()
        for (tx in x0..x1) for (ty in y0..y1) {
            val own = if (offline && layer == Tiles.Layer.TOPO) null else Tiles.get(ctx, layer, z, tx, ty, fetch = !offline)
            val (img, at, part) = own?.let { Triple(it, IntOffset.Zero, IntSize(it.width, it.height)) }
                ?: (if (resort == null) null else Tiles.coarser(ctx, if (layer == Tiles.Layer.TOPO) Tiles.Layer.TERRAIN else layer, z, tx, ty)) ?: continue
            val left = (w / 2 + (tx * 256 - czx) * scale).toFloat()
            val top = (h / 2 + (ty * 256 - czy) * scale).toFloat()
            drawImage(
                img, srcOffset = at, srcSize = part,
                dstOffset = IntOffset(left.toInt(), top.toInt()),
                dstSize = IntSize((left + tilePx).toInt() - left.toInt(), (top + tilePx).toInt() - top.toInt()),
                alpha = when (layer) { Tiles.Layer.TOPO -> if (gray) 0.4f else 0.55f; Tiles.Layer.SLOPE -> 1f; else -> if (gray) 0.5f else 0.9f },
                colorFilter = if (gray) grayFilter else null,
            )
        }
    }
    resort?.let { drawPistes(it, c, eff, gray) }
}

private fun mapColor(g: Grade): Color = when (g) {
    Grade.GREEN -> Color(0xFF2E9E3E)
    Grade.BLUE -> Color(0xFF1565C0)
    Grade.BLACK, Grade.DOUBLE -> Color(0xFF101010)
    Grade.FREERIDE -> Color(0xFFEF6C00)
    Grade.UNRATED -> Color(0xFF616161)
}

/** A preloaded resort's trails and lifts, with names once there's room. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawPistes(s: SavedResort, c: Pair<Double, Double>, eff: Double, gray: Boolean) {
    val w = size.width.toDouble(); val h = size.height.toDouble()
    val k = 2.0.pow(eff)
    val cx = Mercator.x(c.second, eff); val cy = Mercator.y(c.first, eff)
    val seen = s.lines.filter { val l = it.line; l.east * k - cx > -w / 2 && l.west * k - cx < w / 2 && l.south * k - cy > -h / 2 && l.north * k - cy < h / 2 }
    val alpha = if (gray) 0.45f else 0.9f
    for (p in seen.asReversed()) {
        val l = p.line
        val path = Path()
        for (i in l.x.indices) {
            val x = (w / 2 + l.x[i] * k - cx).toFloat(); val y = (h / 2 + l.y[i] * k - cy).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        if (p.lift) {
            drawPath(path, Color(0xFF3A1212).copy(alpha = alpha), style = Stroke(3.dp.toPx(), cap = StrokeCap.Round))
            drawPath(path, Color.White.copy(alpha = alpha), style = Stroke(1.2.dp.toPx(), cap = StrokeCap.Round))
        } else drawPath(path, (if (gray) Color(0xFFB0BEC5) else mapColor(p.grade)).copy(alpha = alpha), style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    if (gray || eff - log2(density.toDouble()) < 13.2) return
    val fill = android.graphics.Paint().apply { isAntiAlias = true; textAlign = android.graphics.Paint.Align.CENTER; textSize = 10.dp.toPx(); isFakeBoldText = true; color = Color.White.toArgb() }
    val halo = android.graphics.Paint(fill).apply { style = android.graphics.Paint.Style.STROKE; strokeWidth = 3.dp.toPx(); color = Palette.bg.toArgb() }
    val taken = ArrayList<android.graphics.RectF>()
    val named = HashSet<String>()
    for (p in seen) {
        val name = p.name ?: continue
        val l = p.line
        // Its middle, if that's on screen and nothing else is there.
        val i = l.x.size / 2
        val mx = if (l.x.size == 2) (l.x[0] + l.x[1]) / 2 else l.x[i]; val my = if (l.y.size == 2) (l.y[0] + l.y[1]) / 2 else l.y[i]
        val x = (w / 2 + mx * k - cx).toFloat(); val y = (h / 2 + my * k - cy).toFloat()
        val half = fill.measureText(name) / 2 + 3.dp.toPx()
        val r = android.graphics.RectF(x - half, y - 9.dp.toPx(), x + half, y + 6.dp.toPx())
        if (r.left < 0 || r.right > w || r.top < 0 || r.bottom > h || name in named || taken.any { android.graphics.RectF.intersects(it, r) }) continue
        named += name; taken += r
        drawContext.canvas.nativeCanvas.drawText(name, x, y + 3.dp.toPx(), halo)
        drawContext.canvas.nativeCanvas.drawText(name, x, y + 3.dp.toPx(), fill)
    }
}

/** Key for the steepness bands. */
@Composable
internal fun SlopeKey() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
        Text("Steepness", color = Palette.muted, fontSize = 11.sp)
        for (b in dev.skitracker.core.Slope.bands) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(Color(b.argb or (0xFF shl 24))))
                Text(" ${b.label}", color = Palette.muted, fontSize = 11.sp)
            }
        }
    }
}

/** Two-finger pinch/pan for a map; one finger is left for scrolling the page. */
internal fun Modifier.mapGestures(key: Any?, onTransform: (zoom: Float, pan: Offset) -> Unit, onReset: () -> Unit, onTap: ((Offset) -> Unit)? = null): Modifier =
    pointerInput(key) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            do {
                val ev = awaitPointerEvent()
                if (ev.changes.count { it.pressed } >= 2) {
                    onTransform(ev.calculateZoom(), ev.calculatePan())
                    ev.changes.forEach { if (it.positionChanged()) it.consume() }
                }
            } while (ev.changes.any { it.pressed })
        }
    }.pointerInput(key) { detectTapGestures(onDoubleTap = { onReset() }, onTap = onTap) }

/** Zoom that fits points spanning [lats] × [lons] in a w × h view with [pad]. */
internal fun fitZoom(minLat: Double, maxLat: Double, minLon: Double, maxLon: Double, w: Double, h: Double, pad: Double): Double {
    val spanX = Mercator.x(maxLon, 0.0) - Mercator.x(minLon, 0.0)
    val spanY = Mercator.y(minLat, 0.0) - Mercator.y(maxLat, 0.0)
    return min(log2((w - 2 * pad) / spanX.coerceAtLeast(1e-9)), log2((h - 2 * pad) / spanY.coerceAtLeast(1e-9))).coerceAtMost(18.0)
}

/** Marker position at [tMs]: the nearest track point. */
internal fun pointAt(s: SessionSummary, tMs: Long): TrackPoint? {
    val t = s.track
    if (t.isEmpty()) return null
    var lo = 0; var hi = t.size - 1
    while (lo < hi) { val m = (lo + hi) / 2; if (t[m].tMs < tMs) lo = m + 1 else hi = m }
    return t[max(0, min(lo, t.size - 1))]
}
