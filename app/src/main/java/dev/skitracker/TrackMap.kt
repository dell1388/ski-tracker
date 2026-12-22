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
import dev.skitracker.core.Leg
import dev.skitracker.core.LegType
import dev.skitracker.core.SessionSummary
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
    }

    const val ATTRIBUTION = "© OpenStreetMap · OpenTopoMap · OpenSnowMap · Mapzen terrain"

    /** Bumped whenever a tile arrives, so maps redraw. */
    val version = MutableStateFlow(0)
    private val mem = LruCache<String, ImageBitmap>(120)
    private val pending: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(4)

    fun get(ctx: Context, layer: Layer, z: Int, x: Int, y: Int): ImageBitmap? {
        val n = 1 shl z
        if (y < 0 || y >= n) return null
        val xx = ((x % n) + n) % n
        val key = "${layer.dir}/$z/$xx/$y"
        mem.get(key)?.let { return it }
        if (pending.add(key)) scope.launch {
            try {
                gate.withPermit { load(ctx.applicationContext, layer, z, xx, y)?.let { mem.put(key, it) } }
            } finally {
                pending.remove(key)
                version.value++
            }
        }
        return null
    }

    private fun load(ctx: Context, layer: Layer, z: Int, x: Int, y: Int): ImageBitmap? {
        val f = File(ctx.filesDir, "tiles/${layer.dir}/$z/$x/$y.png")
        if (!f.exists()) {
            val key = f.path
            if ((failedAt[key] ?: 0L) > System.currentTimeMillis() - 60_000) return null
            val ok = runCatching {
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
            }.isSuccess
            if (!ok) { failedAt[key] = System.currentTimeMillis(); return null }
        }
        return BitmapFactory.decodeFile(f.path)?.asImageBitmap()
    }
}

/** A line ready to draw: Web Mercator at zoom 0, so any zoom is one multiplication. */
private class MapLine(val x: DoubleArray, val y: DoubleArray)

/** The last few days' lines, so scrolling a map off and back on doesn't work them out again. */
private val lineCache = LruCache<Int, Pair<SessionSummary, Map<Leg, MapLine>>>(3)

/**
 * Each run's line at 5 points a second: every GPS fix, with the curve between fixes filled in
 * from the motion sensors ([dev.skitracker.core.TrackFill]). Drawing only; stats use the fixes.
 */
private fun downhillLines(ctx: Context, id: String?, s: SessionSummary): Map<Leg, MapLine> {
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
 * The day's track on a topo map: runs blue and numbered, lifts amber dashed. Pinch with two
 * fingers to zoom and pan (one finger still scrolls the page), double-tap to fit again.
 * [highlight] picks out one leg and fits the map to it; [marker] draws a dot (replay).
 */
@Composable
fun TrackMap(s: SessionSummary, id: String? = null, highlight: Leg? = null, marker: TrackPoint? = null, title: String = "Map") {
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
    val fitPts = remember(pts, highlight) {
        highlight?.let { h -> pts.filter { it.tMs in h.startMs..h.endMs }.takeIf { it.size >= 2 } } ?: pts
    }
    var zoomDelta by remember(s, highlight) { mutableStateOf(0.0) }
    var center by remember(s, highlight) { mutableStateOf<Pair<Double, Double>?>(null) } // lat, lon
    val view = remember { FloatArray(3) } // last fit zoom, width, height

    ChartCard(title, "${runs.size} runs") {
        Canvas(
            Modifier.fillMaxWidth().aspectRatio(1.1f).clipToBounds()
                .pointerInput(s, highlight) {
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
                .pointerInput(s, highlight) { detectTapGestures(onDoubleTap = { zoomDelta = 0.0; center = null }) },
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

/** Map tiles for a view centred on [c] (lat, lon) at zoom [eff]. */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawTiles(ctx: Context, c: Pair<Double, Double>, eff: Double, slope: Boolean = true) {
    val w = size.width.toDouble(); val h = size.height.toDouble()
    for (layer in Tiles.Layer.entries) {
        if (layer == Tiles.Layer.SLOPE && !slope) continue
        val z = floor(eff).toInt().coerceIn(1, layer.maxZoom)
        val scale = 2.0.pow(eff - z)
        val czx = Mercator.x(c.second, z.toDouble()); val czy = Mercator.y(c.first, z.toDouble())
        val x0 = floor((czx - w / 2 / scale) / 256).toInt(); val x1 = floor((czx + w / 2 / scale) / 256).toInt()
        val y0 = floor((czy - h / 2 / scale) / 256).toInt(); val y1 = floor((czy + h / 2 / scale) / 256).toInt()
        if ((x1 - x0 + 1) * (y1 - y0 + 1) > 40) continue
        val tilePx = (256 * scale).toFloat()
        for (tx in x0..x1) for (ty in y0..y1) {
            val img = Tiles.get(ctx, layer, z, tx, ty) ?: continue
            val left = (w / 2 + (tx * 256 - czx) * scale).toFloat()
            val top = (h / 2 + (ty * 256 - czy) * scale).toFloat()
            drawImage(
                img, srcOffset = IntOffset.Zero, srcSize = IntSize(img.width, img.height),
                dstOffset = IntOffset(left.toInt(), top.toInt()),
                dstSize = IntSize((left + tilePx).toInt() - left.toInt(), (top + tilePx).toInt() - top.toInt()),
                alpha = when (layer) { Tiles.Layer.TOPO -> 0.55f; Tiles.Layer.SLOPE -> 1f; else -> 0.9f },
            )
        }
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
internal fun Modifier.mapGestures(key: Any?, onTransform: (zoom: Float, pan: Offset) -> Unit, onReset: () -> Unit): Modifier =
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
    }.pointerInput(key) { detectTapGestures(onDoubleTap = { onReset() }) }

/** Zoom that fits points spanning [lats] × [lons] in a w × h view with [pad]. */
internal fun fitZoom(minLat: Double, maxLat: Double, minLon: Double, maxLon: Double, w: Double, h: Double, pad: Double): Double {
    val spanX = Mercator.x(maxLon, 0.0) - Mercator.x(minLon, 0.0)
    val spanY = Mercator.y(minLat, 0.0) - Mercator.y(maxLat, 0.0)
    return min(log2((w - 2 * pad) / spanX.coerceAtLeast(1e-9)), log2((h - 2 * pad) / spanY.coerceAtLeast(1e-9))).coerceAtMost(18.0)
}

/**
 * Everywhere you've skied: track points from [days] binned into small cells, coloured from
 * blue (once) to red (most often), over the topo map. Pinch with two fingers, double-tap to fit.
 */
@Composable
fun HeatMap(days: List<SessionSummary>, skiingOnly: Boolean, title: String = "Heat map") {
    val ctx = LocalContext.current
    val tilesOn = remember { Settings.mapTiles(ctx) }
    val slopeOn = remember { Settings.slopeShading(ctx) }
    val tileVersion by Tiles.version.collectAsState()
    val pts = remember(days, skiingOnly) {
        val all = days.flatMap { s ->
            val src = if (skiingOnly) s.track.filter { p -> s.runs.any { p.tMs in it.startMs..it.endMs } } else s.track
            val step = maxOf(1, src.size / 6000)
            src.filterIndexed { i, _ -> i % step == 0 }
        }
        DoubleArray(all.size) { all[it].lat } to DoubleArray(all.size) { all[it].lon }
    }
    val (lats, lons) = pts
    if (lats.size < 2) return
    val box = remember(pts) { doubleArrayOf(lats.min(), lats.max(), lons.min(), lons.max()) }
    var zoomDelta by remember(days, skiingOnly) { mutableStateOf(0.0) }
    var center by remember(days, skiingOnly) { mutableStateOf<Pair<Double, Double>?>(null) }
    val fitC = (box[0] + box[1]) / 2 to (box[2] + box[3]) / 2
    val fitAt = remember { DoubleArray(1) }

    ChartCard(title, "${days.size} day${if (days.size == 1) "" else "s"}") {
        Canvas(
            Modifier.fillMaxWidth().aspectRatio(1.1f).clipToBounds().mapGestures(
                days to skiingOnly,
                onTransform = { zc, pan ->
                    val eff = fitAt[0] + zoomDelta
                    val c = center ?: fitC
                    val cx = Mercator.x(c.second, eff) - pan.x
                    val cy = Mercator.y(c.first, eff) - pan.y
                    center = Mercator.lat(cy, eff) to Mercator.lon(cx, eff)
                    if (zc > 0f) zoomDelta = (zoomDelta + log2(zc.toDouble())).coerceIn(-3.0, 6.0)
                },
                onReset = { zoomDelta = 0.0; center = null },
            ),
        ) {
            tileVersion
            val w = size.width.toDouble(); val h = size.height.toDouble()
            val fit = fitZoom(box[0], box[1], box[2], box[3], w, h, 18.dp.toPx().toDouble())
            fitAt[0] = fit
            val eff = fit + zoomDelta
            val c = center ?: fitC
            if (tilesOn) drawTiles(ctx, c, eff, slopeOn)
            val cx = Mercator.x(c.second, eff); val cy = Mercator.y(c.first, eff)
            val cell = 5.dp.toPx()
            val cols = (w / cell).toInt() + 1; val rows = (h / cell).toInt() + 1
            val grid = IntArray(cols * rows)
            for (i in lats.indices) {
                val x = w / 2 + Mercator.x(lons[i], eff) - cx
                val y = h / 2 + Mercator.y(lats[i], eff) - cy
                if (x < 0 || y < 0 || x >= w || y >= h) continue
                grid[(y / cell).toInt() * cols + (x / cell).toInt()]++
            }
            val max = grid.maxOrNull()?.coerceAtLeast(1) ?: 1
            val lnMax = ln(1.0 + max)
            for (r in 0 until rows) for (k in 0 until cols) {
                val n = grid[r * cols + k]
                if (n == 0) continue
                val f = (ln(1.0 + n) / lnMax).toFloat()
                drawRect(heat(f), Offset(k * cell, r * cell), androidx.compose.ui.geometry.Size(cell, cell))
            }
            val a = android.graphics.Paint().apply { isAntiAlias = true; color = Palette.muted.toArgb(); textAlign = android.graphics.Paint.Align.RIGHT; textSize = 8.dp.toPx() }
            if (tilesOn) drawContext.canvas.nativeCanvas.drawText(Tiles.ATTRIBUTION, size.width - 4.dp.toPx(), size.height - 4.dp.toPx(), a)
        }
        if (tilesOn && slopeOn) SlopeKey()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("once ", color = Palette.muted, fontSize = 11.sp)
            for (i in 0..9) Box(Modifier.weight(1f).height(8.dp).background(heat(i / 9f)))
            Text(" most", color = Palette.muted, fontSize = 11.sp)
        }
    }
}

/** 0 → light blue, 0.5 → yellow, 1 → red. */
private fun heat(f: Float): Color {
    val stops = listOf(Color(0xFF4FC3F7), Color(0xFFFFEB3B), Color(0xFFF44336))
    val x = f.coerceIn(0f, 1f) * 2
    val i = x.toInt().coerceAtMost(1)
    val t = x - i
    val a = stops[i]; val b = stops[i + 1]
    return Color(a.red + (b.red - a.red) * t, a.green + (b.green - a.green) * t, a.blue + (b.blue - a.blue) * t, 0.55f + 0.4f * f)
}

/** Marker position at [tMs]: the nearest track point. */
internal fun pointAt(s: SessionSummary, tMs: Long): TrackPoint? {
    val t = s.track
    if (t.isEmpty()) return null
    var lo = 0; var hi = t.size - 1
    while (lo < hi) { val m = (lo + hi) / 2; if (t[m].tMs < tMs) lo = m + 1 else hi = m }
    return t[max(0, min(lo, t.size - 1))]
}
