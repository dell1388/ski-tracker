package dev.skitracker.core

import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max

/** Per-run numbers beyond the basics, for charts and comparisons. */
data class RunInsight(
    /** 1-based run number in the day. */
    val no: Int,
    val leg: Leg,
    /** Average slope of the run, degrees (vertical over distance skied). */
    val avgPitchDeg: Double,
    /** Steepest sustained slope over [Insights.PITCH_WINDOW_M] of travel, degrees. */
    val steepestPitchDeg: Double,
    /** Vertical metres per minute of moving time. */
    val verticalPerMin: Double,
)

/** A point on a chart: x = time (ms) or distance (m), y = the value. */
data class ChartPoint(val x: Double, val y: Double)

/** Analysis built on top of [SessionSummary] for the charts. */
object Insights {
    const val PITCH_WINDOW_M = 60.0
    /** Slower than this on a run is standing around, not a speed skied. */
    const val SPREAD_MIN_MPS = 1.0
    /** Resolution of [speedSpread], about a quarter mph. */
    const val SPREAD_STEP_MPS = 0.1
    /** Smoothing of [speedSpread] (standard deviation), about 1 mph. */
    const val SPREAD_SMOOTH_MPS = 0.5

    /**
     * Thins [pts] to about [maxPoints] for drawing, keeping the first and last point and the
     * lowest and highest [value] in every bucket, so peaks and valleys survive.
     */
    inline fun <T> thin(pts: List<T>, maxPoints: Int, value: (T) -> Double): List<T> {
        if (pts.size <= maxPoints || maxPoints < 4) return pts
        val bucket = (pts.size + maxPoints / 2 - 1) / (maxPoints / 2)
        val out = ArrayList<T>(maxPoints + 2)
        out += pts.first()
        var i = 1
        while (i < pts.size - 1) {
            val end = minOf(i + bucket, pts.size - 1)
            var lo = i; var hi = i
            for (j in i until end) {
                if (value(pts[j]) < value(pts[lo])) lo = j
                if (value(pts[j]) > value(pts[hi])) hi = j
            }
            if (lo == hi) out += pts[lo] else { out += pts[minOf(lo, hi)]; out += pts[maxOf(lo, hi)] }
            i = end
        }
        out += pts.last()
        return out
    }

    /**
     * The part of [pts] (in order of [x]) between [from] and [to] plus one neighbour each side, so
     * a line drawn through it reaches both edges, thinned to about [maxPoints].
     */
    inline fun <T> window(pts: List<T>, from: Double, to: Double, maxPoints: Int, x: (T) -> Double, value: (T) -> Double): List<T> {
        if (pts.isEmpty() || to < from) return emptyList()
        var lo = 0; var hi = pts.size
        while (lo < hi) { val m = (lo + hi) ushr 1; if (x(pts[m]) < from) lo = m + 1 else hi = m }
        val a = (lo - 1).coerceAtLeast(0)
        hi = pts.size
        while (lo < hi) { val m = (lo + hi) ushr 1; if (x(pts[m]) <= to) lo = m + 1 else hi = m }
        val b = lo.coerceAtMost(pts.size - 1)
        return thin(pts.subList(a, b + 1), maxPoints, value)
    }

    /** Every track point inside [leg]. */
    fun legPoints(s: SessionSummary, leg: Leg): List<TrackPoint> {
        val tr = s.track
        val a = tr.binarySearchBy(leg.startMs) { it.tMs }.let { if (it < 0) -it - 1 else it }
        val b = tr.binarySearchBy(leg.endMs) { it.tMs }.let { if (it < 0) -it - 2 else it }
        return if (b < a) emptyList() else tr.subList(a, b + 1)
    }

    /** The track points inside [leg], from the full-resolution track, thinned for drawing. */
    fun legTrack(s: SessionSummary, leg: Leg, maxPoints: Int = 120, value: (TrackPoint) -> Double = { it.altM }): List<TrackPoint> =
        thin(legPoints(s, leg), maxPoints, value)

    fun runs(s: SessionSummary): List<RunInsight> {
        var n = 0
        return s.legs.filter { it.type == LegType.RUN }.map { leg ->
            n++
            val pts = s.track.filter { it.tMs in leg.startMs..leg.endMs }
            RunInsight(
                no = n,
                leg = leg,
                avgPitchDeg = if (leg.distanceM > 0) Math.toDegrees(atan(leg.verticalM / leg.distanceM)) else 0.0,
                steepestPitchDeg = steepest(pts),
                verticalPerMin = if (leg.movingS > 0) leg.verticalM / (leg.movingS / 60) else 0.0,
            )
        }
    }

    /** Steepest drop over any stretch of ~[PITCH_WINDOW_M] horizontal travel. */
    fun steepest(pts: List<TrackPoint>): Double {
        if (pts.size < 3) return 0.0
        val dist = DoubleArray(pts.size)
        for (i in 1 until pts.size) {
            dist[i] = dist[i - 1] + Geo.distanceM(pts[i - 1].lat, pts[i - 1].lon, pts[i].lat, pts[i].lon)
        }
        var best = 0.0
        var j = 0
        for (i in pts.indices) {
            while (j < pts.size && dist[j] - dist[i] < PITCH_WINDOW_M) j++
            if (j >= pts.size) break
            val drop = pts[i].altM - pts[j].altM
            val run = dist[j] - dist[i]
            if (run > 0 && drop > 0) best = max(best, Math.toDegrees(atan(drop / run)))
        }
        return best
    }

    /**
     * How the skiing time spreads over the speeds, as a smooth curve: x = speed (m/s), y = seconds
     * per m/s there, so the area under it is the time on runs at [SPREAD_MIN_MPS] or faster.
     *
     * Speed changes evenly between two GPS points, so the time between them is shared over every
     * speed passed through, not booked at one of them. [smoothMps] then rounds off the noise.
     * Time that would spread past the slowest or fastest speed skied is folded back, so the curve
     * ends there and no time is lost or made up. Empty with under a second of skiing.
     */
    fun speedSpread(s: SessionSummary, smoothMps: Double = SPREAD_SMOOTH_MPS): List<ChartPoint> {
        val parts = s.runs.map { legPoints(s, it) }
        val top = parts.maxOfOrNull { p -> p.maxOfOrNull { it.speedMps } ?: 0.0 } ?: 0.0
        if (top <= SPREAD_MIN_MPS) return emptyList()
        val n = ceil((top - SPREAD_MIN_MPS) / SPREAD_STEP_MPS).toInt().coerceAtLeast(1)
        val step = (top - SPREAD_MIN_MPS) / n
        val sec = DoubleArray(n)
        for (pts in parts) for (i in 1 until pts.size) {
            val dt = (pts[i].tMs - pts[i - 1].tMs) / 1000.0
            if (dt <= 0 || dt > 10) continue
            val lo = minOf(pts[i - 1].speedMps, pts[i].speedMps)
            val hi = max(pts[i - 1].speedMps, pts[i].speedMps)
            if (hi < SPREAD_MIN_MPS) continue
            // In steps from the slowest speed counted; below 0 is too slow to count.
            val a = (lo - SPREAD_MIN_MPS) / step
            val b = (hi - SPREAD_MIN_MPS) / step
            if (b - a < 1e-6) { sec[a.toInt().coerceIn(0, n - 1)] += dt; continue }
            for (k in max(0, a.toInt())..minOf(n - 1, b.toInt())) {
                val share = minOf(b, k + 1.0) - max(a, k.toDouble())
                if (share > 0) sec[k] += dt * share / (b - a)
            }
        }
        if (sec.sum() < 1) return emptyList()

        val sigma = smoothMps / step
        val reach = ceil(3 * sigma).toInt()
        val kernel = DoubleArray(reach + 1) { if (sigma > 0) exp(-0.5 * (it / sigma) * (it / sigma)) else 1.0 }
        val whole = kernel[0] + 2 * (1..reach).sumOf { kernel[it] }
        val out = DoubleArray(n)
        for (k in 0 until n) for (d in -reach..reach) {
            val to = Math.floorMod(k + d, 2 * n)
            out[if (to < n) to else 2 * n - 1 - to] += sec[k] * kernel[abs(d)] / whole
        }
        val pts = ArrayList<ChartPoint>(n + 2)
        pts += ChartPoint(SPREAD_MIN_MPS, out.first() / step)
        for (k in 0 until n) pts += ChartPoint(SPREAD_MIN_MPS + (k + 0.5) * step, out[k] / step)
        pts += ChartPoint(top, out.last() / step)
        return pts
    }

    /** Seconds spent in each speed bin while on runs: x = bin start (m/s). */
    fun speedHistogram(s: SessionSummary, binMps: Double = 2.5, maxMps: Double = 30.0): List<ChartPoint> {
        val bins = DoubleArray((maxMps / binMps).toInt() + 1)
        for (leg in s.runs) {
            val pts = s.track.filter { it.tMs in leg.startMs..leg.endMs }
            for (i in 1 until pts.size) {
                val dt = (pts[i].tMs - pts[i - 1].tMs) / 1000.0
                if (dt <= 0 || dt > 10) continue
                val v = pts[i].speedMps
                if (v < 1.0) continue
                bins[(v / binMps).toInt().coerceIn(0, bins.size - 1)] += dt
            }
        }
        return bins.mapIndexed { i, sec -> ChartPoint(i * binMps, sec) }
    }

    /** Vertical skied per clock hour: x = hour of day (local), y = metres. */
    fun verticalByHour(s: SessionSummary, zone: ZoneId = ZoneId.systemDefault()): List<ChartPoint> {
        val m = sortedMapOf<Int, Double>()
        for (leg in s.runs) {
            val pts = s.track.filter { it.tMs in leg.startMs..leg.endMs }
            for (i in 1 until pts.size) {
                val drop = pts[i - 1].altM - pts[i].altM
                if (drop <= 0) continue
                val h = Instant.ofEpochMilli(pts[i].tMs).atZone(zone).hour
                m[h] = (m[h] ?: 0.0) + drop
            }
        }
        if (m.isEmpty()) return emptyList()
        return (m.firstKey()..m.lastKey()).map { ChartPoint(it.toDouble(), m[it] ?: 0.0) }
    }

    /** Altitude and speed against distance down one run: x = metres from the top. */
    fun runProfile(s: SessionSummary, leg: Leg): Pair<List<ChartPoint>, List<ChartPoint>> {
        val pts = s.track.filter { it.tMs in leg.startMs..leg.endMs }
        val alt = ArrayList<ChartPoint>()
        val spd = ArrayList<ChartPoint>()
        var d = 0.0
        for ((i, p) in pts.withIndex()) {
            if (i > 0) d += Geo.distanceM(pts[i - 1].lat, pts[i - 1].lon, p.lat, p.lon)
            alt += ChartPoint(d, p.altM)
            spd += ChartPoint(d, p.speedMps)
        }
        return alt to spd
    }

    /** Smoothed g-force against distance down one run: x = metres from the top. */
    fun forceProfile(s: SessionSummary, leg: Leg): List<ChartPoint> {
        val pts = s.track.filter { it.tMs in leg.startMs..leg.endMs }
        if (pts.size < 2) return emptyList()
        val t = LongArray(pts.size) { pts[it].tMs }
        val d = DoubleArray(pts.size)
        for (i in 1 until pts.size) d[i] = d[i - 1] + Geo.distanceM(pts[i - 1].lat, pts[i - 1].lon, pts[i].lat, pts[i].lon)
        return s.force.range(leg.startMs, leg.endMs).map { ChartPoint(Filters.interp(t, d, s.force.tMs[it]), s.force.loadG[it].toDouble()) }
    }

    /** Track projected to local metres (x east, y north) for drawing a map without tiles. */
    fun projected(points: List<TrackPoint>): List<ChartPoint> {
        if (points.isEmpty()) return emptyList()
        val lat0 = points.first().lat
        val lon0 = points.first().lon
        val kx = 111_320.0 * cos(Math.toRadians(lat0))
        return points.map { ChartPoint((it.lon - lon0) * kx, (it.lat - lat0) * 111_320.0) }
    }

    /** A few plain-language highlights for the day. */
    fun highlights(s: SessionSummary, runs: List<RunInsight> = runs(s), zone: ZoneId = ZoneId.systemDefault()): List<String> {
        if (runs.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        val fastest = runs.maxBy { it.leg.maxSpeedMps }
        out += "Fastest: run ${fastest.no}"
        val steep = runs.maxBy { it.steepestPitchDeg }
        out += "Steepest pitch: run ${steep.no}, ${steep.steepestPitchDeg.toInt()}°"
        val biggest = runs.maxBy { it.leg.verticalM }
        out += "Most vertical: run ${biggest.no}"
        if (s.turns.isNotEmpty()) {
            val force = runs.maxBy { TurnStats.of(s, it.leg).strongestG }
            val g = TurnStats.of(s, force.leg).strongestG
            if (g > 1) out += "Strongest turn: run ${force.no}, about ${"%.1f".format(g)} g"
        }
        val byHour = verticalByHour(s, zone)
        byHour.maxByOrNull { it.y }?.let { out += "Busiest hour: ${it.x.toInt()}:00" }
        if (s.liftCount > 0) {
            val longest = s.lifts.maxBy { it.waitS }
            if (longest.waitS >= 60) out += "Longest lift line: ${(longest.waitS / 60).toInt()} min"
        }
        return out
    }
}
