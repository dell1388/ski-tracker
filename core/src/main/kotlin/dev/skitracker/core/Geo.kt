package dev.skitracker.core

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

object Geo {
    private const val EARTH_R = 6_371_008.8

    /** Great-circle distance in metres. */
    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2).pow(2) + cos(p1) * cos(p2) * sin(dl / 2).pow(2)
        return 2 * EARTH_R * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    /** Standard-atmosphere altitude (m) for a pressure (hPa). */
    fun pressureToAltM(hPa: Double, seaLevelHPa: Double = 1013.25): Double =
        44330.0 * (1.0 - (hPa / seaLevelHPa).pow(1.0 / 5.255))

    fun altToPressureHPa(altM: Double, seaLevelHPa: Double = 1013.25): Double =
        seaLevelHPa * (1.0 - altM / 44330.0).pow(5.255)
}

internal object Filters {
    fun median(values: DoubleArray, from: Int, to: Int): Double {
        val w = values.copyOfRange(from, to)
        w.sort()
        val n = w.size
        return if (n % 2 == 1) w[n / 2] else (w[n / 2 - 1] + w[n / 2]) / 2
    }

    /** Centered running median, window = 2*half+1 (shrinks at the edges). */
    fun runningMedian(x: DoubleArray, half: Int): DoubleArray =
        DoubleArray(x.size) { i -> median(x, maxOf(0, i - half), minOf(x.size, i + half + 1)) }

    /** Centered moving average, window = 2*half+1 (shrinks at the edges). */
    fun movingAverage(x: DoubleArray, half: Int): DoubleArray {
        val prefix = DoubleArray(x.size + 1)
        for (i in x.indices) prefix[i + 1] = prefix[i] + x[i]
        return DoubleArray(x.size) { i ->
            val a = maxOf(0, i - half)
            val b = minOf(x.size, i + half + 1)
            (prefix[b] - prefix[a]) / (b - a)
        }
    }

    /** Linear interpolation of (t, v) at time t; clamps at the ends. ts must be sorted. */
    fun interp(ts: LongArray, vs: DoubleArray, t: Long): Double {
        if (ts.isEmpty()) return Double.NaN
        if (t <= ts[0]) return vs[0]
        if (t >= ts[ts.size - 1]) return vs[vs.size - 1]
        var lo = 0
        var hi = ts.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (ts[mid] <= t) lo = mid else hi = mid
        }
        val span = (ts[hi] - ts[lo]).toDouble()
        if (span <= 0) return vs[lo]
        val f = (t - ts[lo]) / span
        return vs[lo] + (vs[hi] - vs[lo]) * f
    }
}
