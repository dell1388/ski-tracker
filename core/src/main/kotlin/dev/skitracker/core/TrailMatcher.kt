package dev.skitracker.core

import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot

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
 * Every track point of a run is matched to the nearest piste within [Config.maxRunDistM]. The
 * per-point labels are mode-filtered, then runs of the same piste shorter than
 * [Config.minSegmentPoints] are merged into a neighbour.
 *
 * A lift leg is one ride on one lift, so the ride as a whole picks it: two lifts can run side by
 * side, closer together than the map and GPS are exact, and point by point a ride would be on both.
 */
object TrailMatcher {

    data class Config(
        val maxRunDistM: Double = 35.0,
        val maxLiftDistM: Double = 60.0,
        /** Unnamed pistes count as this much farther away, so a named route wins a tie. */
        val unnamedPenaltyM: Double = 10.0,
        /** A lift is a match if this much of the ride is along it, or the ride covers this much of the lift. */
        val minLiftShare: Double = 0.5,
        val smoothHalfWindow: Int = 3,
        val minSegmentPoints: Int = 10,
        val cellM: Double = 100.0,
    )

    /** Result index matches [SessionSummary.legs]; null where nothing matched. */
    fun match(summary: SessionSummary, pistes: List<Piste>, cfg: Config = Config()): List<LegTrails?> {
        if (pistes.isEmpty() || summary.track.isEmpty()) return summary.legs.map { null }
        val proj = Projection(summary.track.first().lat, summary.track.first().lon)
        val runIndex = SegmentIndex(pistes.filter { it.kind == PisteKind.RUN }, proj, cfg.cellM)
        val lifts = pistes.filter { it.kind == PisteKind.LIFT }.groupBy { it.name?.trim()?.lowercase() ?: "#${it.id}" }.values.map { LiftLine(it, proj) }

        return summary.legs.map { leg ->
            val pts = summary.track.filter { it.tMs in leg.startMs..leg.endMs }
            if (pts.isEmpty()) return@map null
            // Climbs on foot along a lift get its name too, as before.
            if (leg.type != LegType.RUN) return@map ride(pts, proj, lifts, cfg)
            val labels = IntArray(pts.size) { i ->
                val (x, y) = proj.xy(pts[i].lat, pts[i].lon)
                runIndex.nearest(x, y, cfg.maxRunDistM, cfg.unnamedPenaltyM)
            }
            val smooth = modeFilter(labels, cfg.smoothHalfWindow)
            mergeShort(smooth, cfg.minSegmentPoints)

            val segs = ArrayList<TrailSegment>()
            var s = 0
            for (i in 1..smooth.size) {
                if (i == smooth.size || smooth[i] != smooth[s]) {
                    val p = smooth[s]
                    if (p >= 0) {
                        val piste = runIndex.pistes[p]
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

    /** The one lift that fits the ride best along its whole length and at both ends. */
    private fun ride(pts: List<TrackPoint>, proj: Projection, lifts: List<LiftLine>, cfg: Config): LegTrails? {
        // Even steps along the way, so standing in one place has no say.
        val at = ArrayList<Pair<Double, Double>>()
        val ms = ArrayList<Long>()
        for (p in pts) {
            val q = proj.xy(p.lat, p.lon)
            if (at.isEmpty() || hypot(q.first - at.last().first, q.second - at.last().second) >= STEP_M) { at += q; ms += p.tMs }
        }
        var best: LegTrails? = null
        var bestCost = Double.MAX_VALUE
        for (l in lifts) {
            val d = DoubleArray(at.size) { l.distM(at[it].first, at[it].second) }
            val near = d.indices.filter { d[it] <= cfg.maxLiftDistM }
            if (near.isEmpty()) continue
            val share = near.size.toDouble() / d.size
            if (share < cfg.minLiftShare && near.size * STEP_M < cfg.minLiftShare * l.lengthM) continue
            // Being far off is only so bad, or a drive to the lift would decide which lift it was.
            val off = d.sumOf { minOf(it, 2 * cfg.maxLiftDistM) } / d.size
            val a = at[near.first()]; val b = at[near.last()]
            val cost = off + l.endsM(a, b, cfg.maxLiftDistM) + if (l.name == null) cfg.unnamedPenaltyM else 0.0
            if (cost < bestCost) {
                bestCost = cost
                // All of it when all is along the lift; pts past the last step are within a step of it.
                val end = if (near.last() == at.size - 1) pts.last().tMs else ms[near.last()]
                best = LegTrails(listOf(TrailSegment(l.name ?: unnamed(l.first), l.first.detail, ms[near.first()], end)), share)
            }
        }
        return best
    }

    private const val STEP_M = 5.0

    /** One lift, whatever number of ways it's drawn as. */
    private class LiftLine(ways: List<Piste>, proj: Projection) {
        val first = ways.first()
        val name = first.name
        private val lines = ways.map { w -> List(w.lats.size) { proj.xy(w.lats[it], w.lons[it]) } }
        val lengthM = lines.sumOf { l -> l.zipWithNext().sumOf { (p, q) -> hypot(q.first - p.first, q.second - p.second) } }

        fun distM(x: Double, y: Double) = lines.minOf { l -> (1 until l.size).minOf { segDist(x, y, l[it - 1].first, l[it - 1].second, l[it].first, l[it].second) } }

        /** How far a ride from [a] to [b] began and ended from the lift's own ends, each at most [cap]. */
        fun endsM(a: Pair<Double, Double>, b: Pair<Double, Double>, cap: Double): Double {
            val ends = lines.flatMap { listOf(it.first(), it.last()) }
            return listOf(a, b).sumOf { p -> minOf(cap, ends.minOf { hypot(it.first - p.first, it.second - p.second) }) }
        }
    }

    private fun unnamed(p: Piste): String = when (p.kind) {
        PisteKind.RUN -> "Unnamed ${p.detail ?: ""} run".replace("  ", " ")
        PisteKind.LIFT -> "Unnamed ${p.detail?.removeSuffix("_lift")?.replace('_', ' ') ?: ""} lift".replace("  ", " ")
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
    }

    private fun segDist(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val vx = bx - ax; val vy = by - ay
        val len2 = vx * vx + vy * vy
        val t = if (len2 == 0.0) 0.0 else (((px - ax) * vx + (py - ay) * vy) / len2).coerceIn(0.0, 1.0)
        return hypot(px - (ax + t * vx), py - (ay + t * vy))
    }
}
