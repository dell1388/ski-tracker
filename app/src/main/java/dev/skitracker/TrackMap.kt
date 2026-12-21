package dev.skitracker

import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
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
        PISTES("pistes", "https://tiles.opensnowmap.org/pistes/%d/%d/%d.png", 18),
    }

    const val ATTRIBUTION = "© OpenStreetMap contributors · OpenTopoMap (CC-BY-SA) · OpenSnowMap"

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
                    setRequestProperty("User-Agent", "SkiTracker/0.10 (Android; personal ski log)")
                }
                try {
                    if (c.responseCode != 200) error("HTTP ${c.responseCode}")
                    val bytes = c.inputStream.use { it.readBytes() }
                    f.parentFile?.mkdirs()
                    val tmp = File(f.path + ".part")
                    tmp.writeBytes(bytes); tmp.renameTo(f)
                } finally { c.disconnect() }
            }.isSuccess
            if (!ok) { failedAt[key] = System.currentTimeMillis(); return null }
        }
        return BitmapFactory.decodeFile(f.path)?.asImageBitmap()
    }
}

/**
 * The day's track on a topo map: runs blue and numbered, lifts amber dashed. Pinch with two
 * fingers to zoom and pan (one finger still scrolls the page), double-tap to fit again.
 * [highlight] picks out one leg and fits the map to it; [marker] draws a dot (replay).
 */
@Composable
fun TrackMap(s: SessionSummary, highlight: Leg? = null, marker: TrackPoint? = null, title: String = "Map") {
    val ctx = LocalContext.current
    val tilesOn = remember { Settings.mapTiles(ctx) }
    val tileVersion by Tiles.version.collectAsState()
    val pts = remember(s) {
        val step = maxOf(1, s.track.size / 2000)
        s.track.filterIndexed { i, _ -> i % step == 0 }
    }
    if (pts.size < 2) return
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

            if (tilesOn) {
                for (layer in Tiles.Layer.entries) {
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
                            alpha = if (layer == Tiles.Layer.TOPO) 0.55f else 0.9f,
                        )
                    }
                }
            }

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
            draw(pts.first().tMs, pts.last().tMs, Palette.other.copy(alpha = 0.7f), 1.dp.toPx())
            for (leg in s.legs) {
                val dim = highlight != null && leg != highlight
                when (leg.type) {
                    LegType.RUN -> draw(leg.startMs, leg.endMs, if (dim) Palette.run.copy(alpha = 0.3f) else Palette.run, 3.dp.toPx())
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
    }
}

/** Marker position at [tMs]: the nearest track point. */
internal fun pointAt(s: SessionSummary, tMs: Long): TrackPoint? {
    val t = s.track
    if (t.isEmpty()) return null
    var lo = 0; var hi = t.size - 1
    while (lo < hi) { val m = (lo + hi) / 2; if (t[m].tMs < tMs) lo = m + 1 else hi = m }
    return t[max(0, min(lo, t.size - 1))]
}
