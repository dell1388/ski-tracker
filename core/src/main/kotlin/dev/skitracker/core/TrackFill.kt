package dev.skitracker.core

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Fills in the line between GPS fixes on a run, for drawing only. Phones mostly deliver one fix
 * a second, a dot every 10-15 m, which cuts the corners off turns.
 *
 * The motion sensors know how the heading swung between two fixes, so the shape comes from
 * there: walk along the sensor heading at GPS speed, then shift the result smoothly so it goes
 * through every real fix. The sensor heading has no north and swings a different amount than the
 * path does (skidding, pocket), so the general direction comes from the GPS, only the swing
 * around it from the sensors, and the swing's size and the GPS chip's delay are fitted per run. Where the two don't agree, or there is no sensor data, it's a plain
 * smooth curve through the fixes. Fixes are never moved and no stats use the added points.
 */
object TrackFill {

    data class Config(
        val stepMs: Long = 200,
        /** Fixes closer together than this are dense enough as they are. */
        val denseMs: Long = 400,
        /** No sensor shape across a GPS gap longer than this. */
        val maxGapMs: Long = 4_000,
        /** Beyond this it's a straight line. */
        val maxCurveMs: Long = 15_000,
        val fitHalfWindow: Int = 5,
        /** 0..1 agreement between sensor and GPS movement needed to trust the sensor shape. */
        val minAgreement: Double = 0.9,
        /** The sensor swing must cut the mismatch with the GPS to this share of what no swing leaves. */
        val maxMisfit: Double = 0.7,
        val slowTauMs: Long = 8_000,
    )

    class Path(val tMs: LongArray, val lat: DoubleArray, val lon: DoubleArray, /** Share of the filled gaps shaped by the sensors. */ val sensorShare: Double) {
        val size: Int get() = tMs.size
    }

    /** The line for [fixes] (one run's points, in order). Contains every fix exactly. */
    fun fill(fixes: List<TrackPoint>, motion: List<MotionSample>, cfg: Config = Config()): Path {
        val n = fixes.size
        if (n < 3) return Path(LongArray(n) { fixes[it].tMs }, DoubleArray(n) { fixes[it].lat }, DoubleArray(n) { fixes[it].lon }, 0.0)
        val lat0 = fixes[0].lat; val lon0 = fixes[0].lon
        val ky = 111_320.0; val kx = ky * cos(Math.toRadians(lat0))
        val x = DoubleArray(n) { (fixes[it].lon - lon0) * kx }
        val y = DoubleArray(n) { (fixes[it].lat - lat0) * ky }
        val t = LongArray(n) { fixes[it].tMs }

        val shape = sensorShape(fixes, t, x, y, motion, cfg)
        val (vx, vy) = tangents(t, x, y)

        val ot = ArrayList<Long>(); val ox = ArrayList<Double>(); val oy = ArrayList<Double>()
        var filled = 0; var bySensor = 0
        for (i in 0 until n) {
            ot += t[i]; ox += x[i]; oy += y[i]
            if (i == n - 1) break
            val gap = t[i + 1] - t[i]
            if (gap <= cfg.denseMs || gap > cfg.maxCurveMs) continue
            filled++
            val parts = ((gap + cfg.stepMs / 2) / cfg.stepMs).toInt().coerceAtLeast(2)
            val seg = shape?.get(i)
            if (seg != null) bySensor++
            val dt = gap / 1000.0
            for (k in 1 until parts) {
                val u = k.toDouble() / parts
                // Hermite weights: a curve through both fixes with a given direction at each.
                val h10 = u * (1 - u) * (1 - u); val h01 = u * u * (3 - 2 * u); val h11 = u * u * (u - 1)
                ot += t[i] + (gap * u).toLong()
                if (seg == null) {
                    ox += x[i] + h01 * (x[i + 1] - x[i]) + dt * (h10 * vx[i] + h11 * vx[i + 1])
                    oy += y[i] + h01 * (y[i + 1] - y[i]) + dt * (h10 * vy[i] + h11 * vy[i + 1])
                } else {
                    val (sx, sy) = seg.at(u)
                    ox += x[i] + sx + h01 * seg.ex + dt * (h10 * seg.evx0 + h11 * seg.evx1)
                    oy += y[i] + sy + h01 * seg.ey + dt * (h10 * seg.evy0 + h11 * seg.evy1)
                }
            }
        }
        return Path(
            ot.toLongArray(), DoubleArray(oy.size) { lat0 + oy[it] / ky }, DoubleArray(ox.size) { lon0 + ox[it] / kx },
            if (filled > 0) bySensor.toDouble() / filled else 0.0,
        )
    }

    /** Sensor-shaped move between two fixes, and the leftover ([ex],[ey]) to reach the next fix. */
    private class Seg(val sx: DoubleArray, val sy: DoubleArray) {
        var ex = 0.0; var ey = 0.0
        var evx0 = 0.0; var evy0 = 0.0; var evx1 = 0.0; var evy1 = 0.0
        fun at(u: Double): Pair<Double, Double> {
            val f = u * (sx.size - 1); val k = f.toInt().coerceAtMost(sx.size - 2); val r = f - k
            return (sx[k] + (sx[k + 1] - sx[k]) * r) to (sy[k] + (sy[k + 1] - sy[k]) * r)
        }
    }

    private const val SUB = 10

    private fun sensorShape(fixes: List<TrackPoint>, t: LongArray, x: DoubleArray, y: DoubleArray, motion: List<MotionSample>, cfg: Config): Array<Seg?>? {
        val m = motion.filter { it.tMs in t.first() - 2000..t.last() + 2000 && !it.yawDps.isNaN() }
        if (m.size < 10) return null
        val mt = LongArray(m.size) { m[it].tMs }
        val head = DoubleArray(m.size)
        for (i in 1 until m.size) {
            val dt = ((mt[i] - mt[i - 1]) / 1000.0).coerceAtMost(1.0)
            head[i] = head[i - 1] + Math.toRadians((m[i].yawDps + m[i - 1].yawDps) / 2) * dt
        }
        // Slow part = the trail bending plus sensor drift; fast part = turns, whose size gets fitted.
        val half = (cfg.slowTauMs / 2 / ((mt.last() - mt.first()).toDouble() / (m.size - 1)).coerceAtLeast(50.0)).toInt()
        val slow = Filters.movingAverage(head, half)
        val n = t.size
        // The trail's direction from the GPS: where the fixes went over the same few seconds.
        val trail = DoubleArray(n)
        for (i in 0 until n) {
            val a = t[i] - cfg.slowTauMs / 2; val b = t[i] + cfg.slowTauMs / 2
            val c = kotlin.math.atan2(Filters.interp(t, y, b) - Filters.interp(t, y, a), Filters.interp(t, x, b) - Filters.interp(t, x, a))
            trail[i] = if (i == 0) c else trail[i - 1] + Math.IEEEremainder(c - trail[i - 1], 2 * Math.PI)
        }
        val usable = BooleanArray(n - 1) { i ->
            val gap = t[i + 1] - t[i]
            gap <= cfg.maxGapMs && covered(mt, t[i], t[i + 1])
        }
        if (usable.none { it }) return null

        class Try(val dx: Array<DoubleArray>, val dy: Array<DoubleArray>, val agree: DoubleArray, val ox: DoubleArray, val oy: DoubleArray, val score: Double)

        fun attempt(gain: Double, lagMs: Long): Try {
            val swing = DoubleArray(m.size) { gain * (head[it] - slow[it]) }
            val dx = Array(n - 1) { DoubleArray(SUB + 1) }
            val dy = Array(n - 1) { DoubleArray(SUB + 1) }
            for (i in 0 until n - 1) {
                if (!usable[i]) continue
                val dt = (t[i + 1] - t[i]) / 1000.0 / SUB
                for (k in 0 until SUB) {
                    val u = (k + 0.5) / SUB
                    val v = fixes[i].speedMps + (fixes[i + 1].speedMps - fixes[i].speedMps) * u
                    val h = trail[i] + (trail[i + 1] - trail[i]) * u +
                        Filters.interp(mt, swing, t[i] + ((t[i + 1] - t[i]) * u).toLong() - lagMs)
                    dx[i][k + 1] = dx[i][k] + v * cos(h) * dt
                    dy[i][k + 1] = dy[i][k] + v * sin(h) * dt
                }
            }
            // Turn the sensor path onto the GPS path, a window at a time.
            val agree = DoubleArray(n - 1); val ox = DoubleArray(n - 1); val oy = DoubleArray(n - 1)
            val seen = ArrayList<Double>()
            for (i in 0 until n - 1) {
                if (!usable[i]) continue
                var re = 0.0; var im = 0.0; var a = 0.0; var b = 0.0
                for (j in maxOf(0, i - cfg.fitHalfWindow)..minOf(n - 2, i + cfg.fitHalfWindow)) {
                    if (!usable[j]) continue
                    val cx = x[j + 1] - x[j]; val cy = y[j + 1] - y[j]
                    val sx = dx[j][SUB]; val sy = dy[j][SUB]
                    re += cx * sx + cy * sy; im += cy * sx - cx * sy
                    a += cx * cx + cy * cy; b += sx * sx + sy * sy
                }
                val len = hypot(re, im)
                if (len < 1e-9 || a < 1e-9 || b < 1e-9) continue
                agree[i] = len / sqrt(a * b)
                ox[i] = re / len; oy[i] = im / len
                seen += agree[i]
            }
            return Try(dx, dy, agree, ox, oy, // The median, so a few bad stretches don't speak for the whole run.
                if (seen.isEmpty()) 0.0 else Filters.median(seen.toDoubleArray(), 0, seen.size))
        }

        // Swing size, then delay, then swing size again with that delay.
        fun bestGain(lag: Long) = (2..12).maxBy { attempt(it / 10.0, lag).score } / 10.0
        val gain0 = bestGain(100)
        val lag = (-1..4).maxBy { attempt(gain0, it * 100L).score } * 100L
        val best = attempt(bestGain(lag), lag)
        // The same line with no swing at all: sensor data that does no better than this is noise.
        val none = attempt(0.0, 0)
        if (1 - best.score > cfg.maxMisfit * (1 - none.score)) return null
        val segs = arrayOfNulls<Seg>(n - 1)
        for (i in 0 until n - 1) {
            if (!usable[i] || best.agree[i] < cfg.minAgreement || best.agree[i] < none.agree[i]) continue
            val c = best.ox[i]; val s = best.oy[i]
            val sx = DoubleArray(SUB + 1) { best.dx[i][it] * c - best.dy[i][it] * s }
            val sy = DoubleArray(SUB + 1) { best.dx[i][it] * s + best.dy[i][it] * c }
            segs[i] = Seg(sx, sy).also { it.ex = x[i + 1] - x[i] - sx[SUB]; it.ey = y[i + 1] - y[i] - sy[SUB] }
        }
        // Leftover per second at each fix, shared by both sides, so the line has no corners there.
        for (i in 0 until n - 1) {
            val g = segs[i] ?: continue
            val dt = (t[i + 1] - t[i]) / 1000.0
            fun rate(o: Seg?, j: Int): Pair<Double, Double> {
                if (o == null) return g.ex / dt to g.ey / dt
                val d2 = (t[j + 1] - t[j]) / 1000.0
                return (g.ex / dt + o.ex / d2) / 2 to (g.ey / dt + o.ey / d2) / 2
            }
            rate(segs.getOrNull(i - 1), i - 1).let { g.evx0 = it.first; g.evy0 = it.second }
            rate(segs.getOrNull(i + 1), i + 1).let { g.evx1 = it.first; g.evy1 = it.second }
        }
        return segs
    }

    /** Sensor data has no hole in [a]..[b]. */
    private fun covered(mt: LongArray, a: Long, b: Long): Boolean {
        var i = mt.binarySearch(a).let { if (it < 0) -it - 2 else it }
        if (i < 0) return false
        while (i + 1 < mt.size && mt[i] < b) {
            if (mt[i + 1] - mt[i] > 700) return false
            i++
        }
        return mt[i] >= b - 400
    }

    /** Direction and speed at each fix from its neighbours. */
    private fun tangents(t: LongArray, x: DoubleArray, y: DoubleArray): Pair<DoubleArray, DoubleArray> {
        val n = t.size
        fun d(v: DoubleArray) = DoubleArray(n) { i ->
            fun slope(a: Int, b: Int) = (v[b] - v[a]) / ((t[b] - t[a]) / 1000.0).coerceAtLeast(1e-3)
            when (i) {
                0 -> slope(0, 1)
                n - 1 -> slope(n - 2, n - 1)
                else -> {
                    // Weighted so the nearer neighbour counts more across uneven gaps.
                    val h0 = (t[i] - t[i - 1]).toDouble(); val h1 = (t[i + 1] - t[i]).toDouble()
                    (slope(i - 1, i) * h1 + slope(i, i + 1) * h0) / (h0 + h1).coerceAtLeast(1e-3)
                }
            }
        }
        return d(x) to d(y)
    }
}
