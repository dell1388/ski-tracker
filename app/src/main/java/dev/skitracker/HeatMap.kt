package dev.skitracker

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.HeatBands
import dev.skitracker.core.HeatGrid
import dev.skitracker.core.Mountain
import dev.skitracker.core.Mountains
import dev.skitracker.core.SeasonSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

private enum class HeatMode(val label: String) { RUNS("Most skied"), SPEED("Speed") }

/** One hue, brighter = more, so the order reads without the key. */
private val heatColors = listOf(Color(0xFF9C5A24), Color(0xFFC4701C), Color(0xFFE88F1F), Color(0xFFFBB64A), Color(0xFFFFE9A8))

/** The colours for [n] bands, spread over the whole ramp. */
private fun bandColors(n: Int): List<Color> =
    if (n <= 1) listOf(heatColors[2]) else (0 until n).map { heatColors[(it * (heatColors.size - 1f) / (n - 1)).roundToInt()] }

/**
 * Where you ski over the season: every trail coloured by how many runs went down it, or by how
 * fast you go there. Tap a spot for its numbers. The map under it is grey so colour means one thing.
 */
@Composable
internal fun SeasonHeatMap(s: SeasonSummary, units: Units) {
    val ctx = LocalContext.current
    val mountains by produceState<List<Mountain>>(emptyList(), s) { value = withContext(Dispatchers.Default) { Mountains.group(s.days) } }
    var pick by remember(s) { mutableIntStateOf(0) }
    val m = mountains.getOrNull(pick) ?: return
    fun name(m: Mountain) = m.name ?: ("Unnamed, " + SessionStore.shortDay(m.days.first().summary.startMs))
    var mode by remember { mutableStateOf(HeatMode.RUNS) }
    val grid by produceState<HeatGrid?>(null, m) { value = null; value = withContext(Dispatchers.Default) { HeatGrid.of(m.days) } }

    val runs = m.days.sumOf { it.summary.runCount }
    ChartCard("Heat map" + (m.name?.let { " · $it" } ?: ""), "$runs run${if (runs == 1) "" else "s"}") {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(HeatMode.entries.toList()) { x -> FilterChip(selected = mode == x, onClick = { mode = x }, label = { Text(x.label) }) }
            if (mountains.size > 1) items(mountains.size) { i -> FilterChip(selected = pick == i, onClick = { pick = i }, label = { Text(name(mountains[i])) }) }
        }
        val g = grid
        if (g == null) Box(Modifier.fillMaxWidth().aspectRatio(1.1f)) else HeatCanvas(g, mode, units, tilesOn = remember { Settings.mapTiles(ctx) })
    }
}

@Composable
private fun HeatCanvas(g: HeatGrid, mode: HeatMode, units: Units, tilesOn: Boolean) {
    val ctx = LocalContext.current
    val tileVersion by Tiles.version.collectAsState()
    val bands = remember(g, mode, units.imperial) {
        if (mode == HeatMode.RUNS) HeatBands.runs(g.maxRuns)
        else HeatBands.speeds(g.allCells().map { it.avgSpeedMps }, if (units.imperial) 2.236936 else 3.6)
    }
    val colors = remember(bands) { bandColors(bands.size) }
    var zoomDelta by remember(g) { mutableStateOf(0.0) }
    var center by remember(g) { mutableStateOf<Pair<Double, Double>?>(null) }
    var tapped by remember(g) { mutableStateOf<Pair<Double, Double>?>(null) }
    var grow by remember(g) { mutableIntStateOf(0) }
    val fitC = (g.south + g.north) / 2 to (g.west + g.east) / 2
    val view = remember { DoubleArray(4) } // zoom that fits, width, height, px per dp

    // The coloured ground, one pixel per grid square, stretched over the map when drawn.
    val image by produceState<ImageBitmap?>(null, g, bands, grow) {
        value = withContext(Dispatchers.Default) {
            val band = g.bands(grow) { c -> bands.of(if (mode == HeatMode.RUNS) c.runs.toDouble() else c.avgSpeedMps) }
            val argb = IntArray(colors.size) { colors[it].toArgb() }
            Bitmap.createBitmap(IntArray(band.size) { if (band[it] < 0) 0 else argb[band[it]] }, g.cols, g.rows, Bitmap.Config.ARGB_8888).asImageBitmap()
        }
    }

    Canvas(
        Modifier.fillMaxWidth().aspectRatio(1.1f).testTag("heat map").clipToBounds().mapGestures(
            g,
            onTransform = { zc, pan ->
                val eff = view[0] + zoomDelta
                val c = center ?: fitC
                center = Mercator.lat(Mercator.y(c.first, eff) - pan.y, eff) to Mercator.lon(Mercator.x(c.second, eff) - pan.x, eff)
                if (zc > 0f) zoomDelta = (zoomDelta + log2(zc.toDouble())).coerceIn(-1.0, 6.0)
            },
            onReset = { zoomDelta = 0.0; center = null },
            onTap = { p ->
                val eff = view[0] + zoomDelta
                val c = center ?: fitC
                val at = Mercator.lat(Mercator.y(c.first, eff) + p.y - view[2] / 2, eff) to Mercator.lon(Mercator.x(c.second, eff) + p.x - view[1] / 2, eff)
                tapped = if (g.near(at.first, at.second, tapReachM(at.first, eff, view[3])) == null) null else at
            },
        ),
    ) {
        tileVersion // redraw when tiles arrive
        val w = size.width.toDouble(); val h = size.height.toDouble()
        val fit = fitZoom(g.south, g.north, g.west, g.east, w, h, 8.dp.toPx().toDouble())
        view[0] = fit; view[1] = w; view[2] = h; view[3] = 1.dp.toPx().toDouble()
        val eff = fit + zoomDelta
        val c = center ?: fitC
        if (tilesOn) drawTiles(ctx, c, eff, slope = false, gray = true)
        val cx = Mercator.x(c.second, eff); val cy = Mercator.y(c.first, eff)
        fun o(lat: Double, lon: Double) = Offset((w / 2 + Mercator.x(lon, eff) - cx).toFloat(), (h / 2 + Mercator.y(lat, eff) - cy).toFloat())

        val a = o(g.north, g.west); val b = o(g.south, g.east)
        // Zoomed out a trail is only a few pixels wide: widen it to at least 5 dp.
        val cellPx = (b.x - a.x) / g.cols
        val short = 2.5.dp.toPx() - (HeatGrid.REACH_M / g.cellM).toFloat() * cellPx
        val need = if (short <= 0) 0 else ceil(short / cellPx).toInt().coerceIn(0, 4)
        if (need != grow) grow = need
        image?.let {
            drawImage(
                it, srcOffset = IntOffset.Zero, srcSize = IntSize(it.width, it.height),
                dstOffset = IntOffset(a.x.roundToInt(), a.y.roundToInt()),
                dstSize = IntSize((b.x - a.x).roundToInt().coerceAtLeast(1), (b.y - a.y).roundToInt().coerceAtLeast(1)),
                alpha = 0.92f, filterQuality = FilterQuality.Low,
            )
        }
        tapped?.let { (la, lo) ->
            val p = o(la, lo)
            drawCircle(Palette.bg, 9.dp.toPx(), p, style = Stroke(4.dp.toPx()))
            drawCircle(Color.White, 9.dp.toPx(), p, style = Stroke(2.dp.toPx()))
        }
        if (tilesOn) {
            val t = android.graphics.Paint().apply { isAntiAlias = true; color = Palette.muted.toArgb(); textAlign = android.graphics.Paint.Align.RIGHT; textSize = 8.dp.toPx() }
            drawContext.canvas.nativeCanvas.drawText(Tiles.ATTRIBUTION, size.width - 4.dp.toPx(), size.height - 4.dp.toPx(), t)
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        bands.labels.forEachIndexed { i, l ->
            Column(Modifier.weight(1f)) {
                Box(Modifier.fillMaxWidth().height(8.dp).background(colors[i]))
                Text(l, color = Palette.muted, fontSize = 11.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            }
        }
        Text(if (mode == HeatMode.RUNS) "  runs" else "  ${units.speedUnit} avg", color = Palette.muted, fontSize = 11.sp)
    }
    // Two lines whether or not a spot is picked, so the page doesn't move.
    val cell = tapped?.let { (la, lo) -> g.near(la, lo, tapReachM(la, view[0] + zoomDelta, view[3])) }
    Text(
        when {
            cell == null -> "Tap a trail for its numbers"
            else -> (cell.trail ?: "This spot") + " · ${cell.runs} run${if (cell.runs == 1) "" else "s"}"
        },
        fontSize = 14.sp, maxLines = 1,
        color = if (cell == null) Palette.muted else Color.Unspecified, fontWeight = if (cell == null) null else FontWeight.SemiBold,
    )
    Text(
        cell?.let { "avg ${units.speed(it.avgSpeedMps)} · top ${units.speed(it.topSpeedMps)} · last ${SessionStore.shortDay(it.lastMs)}" }
            ?: "Pinch to zoom, double-tap to fit",
        color = Palette.muted, fontSize = 13.sp, maxLines = 1,
    )
}

/** A fingertip (20 dp) in metres on the ground at zoom [eff]. */
private fun tapReachM(lat: Double, eff: Double, pxPerDp: Double): Double =
    20 * pxPerDp * 40_075_016.7 * cos(Math.toRadians(lat)) / (256.0 * 2.0.pow(eff))
