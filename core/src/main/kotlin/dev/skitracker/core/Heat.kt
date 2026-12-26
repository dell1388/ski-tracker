package dev.skitracker.core

import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Where you ski, in runs: every patch of ground knows how many different runs came through it and
 * how fast they went. A run counts once however long it stays, so standing in one spot or
 * skiing slowly doesn't make a place "hot".
 */
class HeatGrid private constructor(
    val south: Double, val west: Double, val north: Double, val east: Double,
    val cols: Int, val rows: Int, val cellM: Double,
    /** Cell number per grid square, row 0 at the north; -1 where nobody skied. */
    private val index: IntArray,
    private val cells: List<Cell>,
) {
    /** One patch of ground. */
    class Cell internal constructor() {
        var runs = 0; internal set
        internal var speedSum = 0.0
        /** Average over the runs of each run's speed here. */
        val avgSpeedMps: Double get() = if (runs > 0) speedSum / runs else 0.0
        var topSpeedMps = 0.0; internal set
        var lastMs = 0L; internal set
        /** The time zone of [lastMs]; null if not known. */
        var zone: java.time.ZoneId? = null; internal set
        /** Trail name from the latest run that has one. */
        var trail: String? = null; internal set
        // The run being added.
        internal var n = 0; internal var sum = 0.0; internal var name: String? = null
    }

    /** A patch and its middle. */
    class Spot(val cell: Cell, val lat: Double, val lon: Double)

    val maxRuns: Int get() = cells.maxOfOrNull { it.runs } ?: 0
    val cellCount: Int get() = cells.size
    fun allCells(): List<Cell> = cells

    fun cell(col: Int, row: Int): Cell? =
        if (col !in 0 until cols || row !in 0 until rows) null else index[row * cols + col].let { if (it < 0) null else cells[it] }

    /** The skied patch nearest to a place, within [reachM]. */
    fun near(lat: Double, lon: Double, reachM: Double): Spot? {
        val x = (lon - west) / (east - west) * cols - 0.5
        val y = (north - lat) / (north - south) * rows - 0.5
        val r = reachM / cellM
        var best: Spot? = null; var bestD = r
        for (row in floor(y - r).toInt()..ceil(y + r).toInt()) for (col in floor(x - r).toInt()..ceil(x + r).toInt()) {
            val c = cell(col, row) ?: continue
            val d = hypot(col - x, row - y)
            if (d < bestD || (d == bestD && best == null)) {
                best = Spot(c, north - (row + 0.5) / rows * (north - south), west + (col + 0.5) / cols * (east - west)); bestD = d
            }
        }
        return best
    }

    /**
     * Band number (0-based) per grid square from [band], -1 where empty. [grow] widens thin lines
     * by that many squares for a zoomed-out view, without changing any square that has its own.
     */
    fun bands(grow: Int = 0, band: (Cell) -> Int): IntArray {
        val per = IntArray(cells.size) { band(cells[it]) }
        var out = IntArray(index.size) { if (index[it] < 0) -1 else per[index[it]] }
        repeat(grow) {
            val src = out
            val dst = src.copyOf()
            for (r in 0 until rows) for (c in 0 until cols) {
                val i = r * cols + c
                if (src[i] < 0) continue
                for (d in 0 until 4) {
                    val cc = c + DX[d]; val rr = r + DY[d]
                    if (cc !in 0 until cols || rr !in 0 until rows) continue
                    val j = rr * cols + cc
                    if (src[j] < 0 && src[i] > dst[j]) dst[j] = src[i]
                }
            }
            out = dst
        }
        return out
    }

    companion object {
        /** Runs this close to a place count as having skied it: about half a trail's width. */
        const val REACH_M = 20.0
        private const val CELL_M = 5.0
        private const val MAX_SIDE = 1400
        /** Places along a run this far apart mark the ground around them. */
        private const val STEP_M = 10.0
        /** Speed is averaged over this long each way, so one odd fix doesn't make a spot. */
        private const val SMOOTH_MS = 4_000L
        private const val MARGIN_M = 60.0
        /** No line across a GPS gap longer than this. */
        private const val MAX_GAP_MS = 15_000L
        private val DX = intArrayOf(1, -1, 0, 0)
        private val DY = intArrayOf(0, 0, 1, -1)

        fun of(days: List<DayRecord>, cellM: Double = CELL_M): HeatGrid? {
            var s = 90.0; var n = -90.0; var w = 180.0; var e = -180.0
            for (d in days) {
                if (d.digest != null) {
                    val b = d.digest.box ?: continue
                    s = min(s, b.south); n = max(n, b.north); w = min(w, b.west); e = max(e, b.east)
                } else for (leg in d.summary.runs) for (p in Insights.legPoints(d.summary, leg)) {
                    s = min(s, p.lat); n = max(n, p.lat); w = min(w, p.lon); e = max(e, p.lon)
                }
            }
            if (n < s) return null
            val ky = 111_320.0; val kx = ky * cos(Math.toRadians((s + n) / 2)).coerceAtLeast(0.05)
            s -= MARGIN_M / ky; n += MARGIN_M / ky; w -= MARGIN_M / kx; e += MARGIN_M / kx
            val cell = max(cellM, max((n - s) * ky, (e - w) * kx) / MAX_SIDE)
            val rows = ceil((n - s) * ky / cell).toInt().coerceAtLeast(1)
            val cols = ceil((e - w) * kx / cell).toInt().coerceAtLeast(1)
            // Whole squares, so the box and the grid agree exactly.
            s = n - rows * cell / ky; e = w + cols * cell / kx

            val index = IntArray(rows * cols) { -1 }
            val cells = ArrayList<Cell>()
            val touched = ArrayList<Cell>()
            val r = max(REACH_M / cell, 0.75)
            for (d in days.sortedBy { it.summary.startMs }) {
                val sum = d.withTrack() // one day at a time
                for ((li, leg) in sum.legs.withIndex()) {
                    if (leg.type != LegType.RUN) continue
                    val names = d.trails?.getOrNull(li)?.segments.orEmpty().filter { !it.name.startsWith("Unnamed") }
                    touched.clear()
                    fun stamp(lat: Double, lon: Double, speed: Double, top: Double, t: Long) {
                        val x = (lon - w) * kx / cell - 0.5; val y = (n - lat) * ky / cell - 0.5
                        val name = names.firstOrNull { t in it.startMs..it.endMs }?.name
                        for (row in ceil(y - r).toInt()..floor(y + r).toInt()) for (col in ceil(x - r).toInt()..floor(x + r).toInt()) {
                            if (row !in 0 until rows || col !in 0 until cols) continue
                            if ((col - x) * (col - x) + (row - y) * (row - y) > r * r) continue
                            val i = row * cols + col
                            if (index[i] < 0) { index[i] = cells.size; cells += Cell() }
                            val c = cells[index[i]]
                            if (c.n == 0) touched += c
                            c.n++; c.sum += speed
                            if (name != null && c.name == null) c.name = name
                            if (top > c.topSpeedMps) c.topSpeedMps = top
                        }
                    }
                    // Evenly spaced along the line, not one per fix: slow parts have many more fixes.
                    val pts = Insights.legPoints(sum, leg)
                    val v = smoothSpeed(pts)
                    val step = max(STEP_M, cell)
                    var since = 0.0
                    for ((i, p) in pts.withIndex()) {
                        val q = pts.getOrNull(i - 1)
                        if (q == null || p.tMs - q.tMs > MAX_GAP_MS) { stamp(p.lat, p.lon, v[i], p.speedMps, p.tMs); since = 0.0; continue }
                        val len = Geo.distanceM(q.lat, q.lon, p.lat, p.lon)
                        val top = max(q.speedMps, p.speedMps)
                        var at = step - since
                        while (at <= len) {
                            val u = at / len
                            stamp(q.lat + (p.lat - q.lat) * u, q.lon + (p.lon - q.lon) * u, v[i - 1] + (v[i] - v[i - 1]) * u, top, q.tMs + ((p.tMs - q.tMs) * u).toLong())
                            at += step
                        }
                        since = len - (at - step)
                    }
                    for (c in touched) {
                        c.runs++; c.speedSum += c.sum / c.n; c.lastMs = leg.startMs; c.zone = d.zone
                        if (c.name != null) c.trail = c.name
                        c.n = 0; c.sum = 0.0; c.name = null
                    }
                }
            }
            return HeatGrid(s, w, n, e, cols, rows, cell, index, cells)
        }

        private fun smoothSpeed(p: List<TrackPoint>): DoubleArray {
            val out = DoubleArray(p.size)
            var a = 0; var b = 0; var sum = 0.0
            for (i in p.indices) {
                while (b < p.size && p[b].tMs <= p[i].tMs + SMOOTH_MS) sum += p[b++].speedMps
                while (p[a].tMs < p[i].tMs - SMOOTH_MS) sum -= p[a++].speedMps
                out[i] = max(0.0, sum / (b - a))
            }
            return out
        }
    }
}

/** The colour steps of a heat map: a value belongs to the last band whose [from] it reaches. */
class HeatBands(val from: List<Double>, val labels: List<String>) {
    val size: Int get() = from.size
    fun of(v: Double): Int = from.indexOfLast { v >= it }.coerceAtLeast(0)

    companion object {
        /** Runs: each number its own band up to 5, then doubling (1, 2–3, 4–7, 8–15, 16+). */
        fun runs(max: Int): HeatBands {
            if (max <= 5) return HeatBands((1..max(max, 1)).map { it.toDouble() }, (1..max(max, 1)).map { "$it" })
            val from = listOf(1, 2, 4, 8, 16).filter { it <= max }
            return HeatBands(from.map { it.toDouble() }, from.mapIndexed { i, a ->
                val b = from.getOrNull(i + 1)?.minus(1)
                when (b) { null -> "$a+"; a -> "$a"; else -> "$a–$b" }
            })
        }

        /** Up to 5 bands at round numbers over most of [speeds]; [perMps] turns m/s into the shown unit. */
        fun speeds(speeds: List<Double>, perMps: Double): HeatBands {
            if (speeds.isEmpty()) return HeatBands(listOf(0.0), listOf("0+"))
            val v = speeds.sorted()
            val lo = v[(v.size * 0.05).toInt().coerceAtMost(v.size - 1)] * perMps
            val hi = v[(v.size * 0.95).toInt().coerceAtMost(v.size - 1)] * perMps
            var step = 40; var base = 0
            for (k in listOf(2, 3, 4, 5, 10, 15, 20, 40)) {
                base = floor(lo / k).toInt() * k
                if ((hi - base) / k <= 5) { step = k; break }
            }
            val n = ceil((hi - base) / step).toInt().coerceIn(1, 5)
            val from = (0 until n).map { base + it * step }
            return HeatBands(from.map { it / perMps }, from.mapIndexed { i, a ->
                when {
                    i == n - 1 -> "$a+"
                    i == 0 -> "<${a + step}"
                    else -> "$a–${a + step}"
                }
            })
        }
    }
}

/** Days at one ski area. [name] is null while none of them has map data. */
data class Mountain(val name: String?, val days: List<DayRecord>)

object Mountains {
    const val NEAR_M = 12_000.0

    /**
     * Days by ski area, most days first. A day whose area isn't known yet joins the nearest one
     * within [NEAR_M] instead of dropping out.
     */
    fun group(days: List<DayRecord>): List<Mountain> {
        class G(val name: String?, val lat: Double, val lon: Double) { val days = ArrayList<DayRecord>() }
        val out = ArrayList<G>()
        for (d in days.sortedBy { it.area == null }) {
            val first = (if (d.digest != null) d.digest.first else d.summary.runs.firstOrNull()?.let { Insights.legPoints(d.summary, it).firstOrNull() }?.let { LiftPoint(it.lat, it.lon) }) ?: continue
            val g = if (d.area != null) out.firstOrNull { it.name == d.area }
            else out.minByOrNull { Geo.distanceM(it.lat, it.lon, first.lat, first.lon) }?.takeIf { Geo.distanceM(it.lat, it.lon, first.lat, first.lon) <= NEAR_M }
            (g ?: G(d.area, first.lat, first.lon).also { out += it }).days += d
        }
        return out.sortedByDescending { it.days.size }.map { g -> Mountain(g.name, g.days.sortedBy { it.summary.startMs }) }
    }
}
