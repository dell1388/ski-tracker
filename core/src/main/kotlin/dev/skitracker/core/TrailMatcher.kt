package dev.skitracker.core

import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sqrt

/** A stretch of one leg spent on one named trail or lift. */
data class TrailSegment(
    val name: String,
    val detail: String?,
    val startMs: Long,
    val endMs: Long,
) {
    val durationS: Double get() = (endMs - startMs) / 1000.0
}

/** Match result for one leg (run or lift). */
data class LegTrails(val segments: List<TrailSegment>, val coverage: Double) {
    /** Trail with the most time on it. */
    val primary: TrailSegment? get() = segments.maxByOrNull { it.durationS }

    /** "Bear Paw", or "Bear Paw → Lower Gulch" when a run spans trails. */
    val label: String?
        get() {
            if (segments.isEmpty()) return null
            val names = segments.map { it.name }.fold(ArrayList<String>()) { acc, n -> if (acc.lastOrNull() != n) acc += n; acc }
            return if (names.size <= 3) names.joinToString(" → ") else "${names.first()} → … → ${names.last()}"
        }
}

/**
 * Snaps runs to OSM downhill pistes and lifts to aerialways.
 *
 * Every track point of a leg is matched to the nearest piste segment of the right kind within
 * [Config.maxRunDistM] / [Config.maxLiftDistM]. The per-point labels are mode-filtered, then
 * runs of the same piste shorter than [Config.minSegmentPoints] are merged into a neighbour.
 */
object TrailMatcher {

    data class Config(
        val maxRunDistM: Double = 35.0,
        val maxLiftDistM: Double = 60.0,
        /** Unnamed pistes count as this much farther away, so a named route wins a tie. */
        val unnamedPenaltyM: Double = 10.0,
        val smoothHalfWindow: Int = 3,
        val minSegmentPoints: Int = 10,
        val cellM: Double = 100.0,
    )

    /** Result index matches [SessionSummary.legs]; null where nothing matched. */
    fun match(summary: SessionSummary, pistes: List<Piste>, cfg: Config = Config()): List<LegTrails?> {
        if (pistes.isEmpty() || summary.track.isEmpty()) return summary.legs.map { null }
        val proj = Projection(summary.track.first().lat, summary.track.first().lon)
        val runIndex = SegmentIndex(pistes.filter { it.kind == PisteKind.RUN }, proj, cfg.cellM)
        val liftIndex = SegmentIndex(pistes.filter { it.kind == PisteKind.LIFT }, proj, cfg.cellM)

        return summary.legs.map { leg ->
            val pts = summary.track.filter { it.tMs in leg.startMs..leg.endMs }
            if (pts.isEmpty()) return@map null
            val isRun = leg.type == LegType.RUN
            val index = if (isRun) runIndex else liftIndex
            val maxD = if (isRun) cfg.maxRunDistM else cfg.maxLiftDistM

            val labels = IntArray(pts.size) { i ->
                val (x, y) = proj.xy(pts[i].lat, pts[i].lon)
                index.nearest(x, y, maxD, cfg.unnamedPenaltyM)
            }
            val smooth = modeFilter(labels, cfg.smoothHalfWindow)
            mergeShort(smooth, cfg.minSegmentPoints)

            val segs = ArrayList<TrailSegment>()
            var s = 0
            for (i in 1..smooth.size) {
                if (i == smooth.size || smooth[i] != smooth[s]) {
                    val p = smooth[s]
                    if (p >= 0) {
                        val piste = index.pistes[p]
                        val name = piste.name ?: unnamed(piste)
                        val last = segs.lastOrNull()
                        if (last != null && last.name == name && last.endMs >= pts[s].tMs - 2_000) {
                            segs[segs.size - 1] = last.copy(endMs = pts[i - 1].tMs)
                        } else {
                            segs += TrailSegment(name, piste.detail, pts[s].tMs, pts[i - 1].tMs)
                        }
                    }
                    s = i
                }
            }
            val coverage = smooth.count { it >= 0 }.toDouble() / smooth.size
            if (segs.isEmpty()) null else LegTrails(segs, coverage)
        }
    }

    private fun unnamed(p: Piste): String = when (p.kind) {
        PisteKind.RUN -> "Unnamed ${p.detail ?: ""} run".replace("  ", " ")
        PisteKind.LIFT -> "Unnamed ${p.detail?.replace('_', ' ') ?: ""} lift".replace("  ", " ")
    }

    private fun modeFilter(x: IntArray, half: Int): IntArray = IntArray(x.size) { i ->
        val counts = HashMap<Int, Int>()
        for (j in maxOf(0, i - half)..minOf(x.size - 1, i + half)) counts.merge(x[j], 1, Int::plus)
        val best = counts.maxByOrNull { it.value }!!
        // Keep the point's own label on a tie, so boundaries don't drift.
        if ((counts[x[i]] ?: 0) == best.value) x[i] else best.key
    }

    /** Replace runs shorter than [min] points with the label of the longer neighbour. */
    private fun mergeShort(x: IntArray, min: Int) {
        var changed = true
        while (changed) {
            changed = false
            val runs = ArrayList<IntArray>() // start, end(exclusive)
            var s = 0
            for (i in 1..x.size) if (i == x.size || x[i] != x[s]) { runs += intArrayOf(s, i); s = i }
            if (runs.size < 2) return
            // Shortest short run first.
            val k = runs.indices.filter { runs[it][1] - runs[it][0] < min }.minByOrNull { runs[it][1] - runs[it][0] } ?: return
            val prev = runs.getOrNull(k - 1)
            val next = runs.getOrNull(k + 1)
            val into = when {
                prev == null -> next!!
                next == null -> prev
                prev[1] - prev[0] >= next[1] - next[0] -> prev
                else -> next
            }
            val label = x[into[0]]
            for (i in runs[k][0] until runs[k][1]) x[i] = label
            changed = true
        }
    }

    /** Local equirectangular projection to metres; plenty accurate within a ski area. */
    internal class Projection(lat0: Double, private val lon0: Double) {
        private val lat0 = lat0
        private val kx = 111_320.0 * cos(Math.toRadians(lat0))
        fun xy(lat: Double, lon: Double) = (lon - lon0) * kx to (lat - lat0) * 111_320.0
    }

    /** Grid index of polyline segments for nearest-segment lookup. */
    private class SegmentIndex(val pistes: List<Piste>, proj: Projection, private val cell: Double) {
        private val xs = ArrayList<DoubleArray>()
        private val ys = ArrayList<DoubleArray>()
        private val grid = HashMap<Long, MutableList<Int>>() // cell -> encoded (piste shl 20 | segment)

        init {
            for ((p, piste) in pistes.withIndex()) {
                val px = DoubleArray(piste.lats.size)
                val py = DoubleArray(piste.lats.size)
                for (k in piste.lats.indices) {
                    val (x, y) = proj.xy(piste.lats[k], piste.lons[k])
                    px[k] = x; py[k] = y
                }
                xs += px; ys += py
                for (k in 0 until px.size - 1) {
                    val x0 = minOf(px[k], px[k + 1]); val x1 = maxOf(px[k], px[k + 1])
                    val y0 = minOf(py[k], py[k + 1]); val y1 = maxOf(py[k], py[k + 1])
                    for (cx in c(x0)..c(x1)) for (cy in c(y0)..c(y1)) {
                        grid.getOrPut(key(cx, cy)) { ArrayList() } += (p shl 20) or k
                    }
                }
            }
        }

        private fun c(v: Double) = floor(v / cell).toInt()
        private fun key(cx: Int, cy: Int) = (cx.toLong() shl 32) xor (cy.toLong() and 0xffffffffL)

        /** Index of the nearest piste within maxD (after penalty), or -1. */
        fun nearest(x: Double, y: Double, maxD: Double, unnamedPenalty: Double): Int {
            if (pistes.isEmpty()) return -1
            val r = ((maxD + unnamedPenalty) / cell).toInt() + 1
            val cx = c(x); val cy = c(y)
            var best = -1
            var bestD = Double.MAX_VALUE
            for (dx in -r..r) for (dy in -r..r) {
                val list = grid[key(cx + dx, cy + dy)] ?: continue
                for (code in list) {
                    val p = code ushr 20
                    val k = code and 0xFFFFF
                    var d = segDist(x, y, xs[p][k], ys[p][k], xs[p][k + 1], ys[p][k + 1])
                    if (d > maxD) continue
                    if (pistes[p].name == null) d += unnamedPenalty
                    if (d < bestD) { bestD = d; best = p }
                }
            }
            return best
        }

        private fun segDist(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
            val vx = bx - ax; val vy = by - ay
            val len2 = vx * vx + vy * vy
            val t = if (len2 == 0.0) 0.0 else (((px - ax) * vx + (py - ay) * vy) / len2).coerceIn(0.0, 1.0)
            val dx = px - (ax + t * vx); val dy = py - (ay + t * vy)
            return sqrt(dx * dx + dy * dy)
        }
    }
}
