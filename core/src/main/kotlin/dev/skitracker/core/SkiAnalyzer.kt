package dev.skitracker.core

import kotlin.math.abs
import kotlin.math.max

/**
 * Turns raw GPS + barometer + detected jumps into runs, lifts and session stats.
 *
 * Pipeline:
 *  1. Drop bad fixes, clean speed (doppler, else position-derived; median-filtered, capped).
 *  2. Altitude: barometer for shape (precise, smooth), GPS for absolute level and weather drift
 *     (rolling-median offset). Falls back to smoothed GPS altitude with no barometer.
 *  3. Zigzag segmentation: a turning point needs an altitude reversal of [Config.pivotM].
 *     Down legs are runs, up legs are lifts (or climbs if slow, i.e. hiking/skinning).
 *  4. Trim each leg to where it's actually moving, compute per-leg stats, attach jumps.
 */
object SkiAnalyzer {

    data class Config(
        /** Minimum altitude reversal that splits legs. */
        val pivotM: Double = 25.0,
        /** Fixes worse than this horizontal accuracy are dropped. */
        val maxAccuracyM: Double = 40.0,
        /** Fixes worse than this are kept for shape but not used to anchor altitude. */
        val anchorAccuracyM: Double = 25.0,
        val maxSpeedMps: Double = 50.0,
        val movingSpeedMps: Double = 1.0,
        /** Run start/end = first/last point above this speed. */
        val runTrimSpeedMps: Double = 2.0,
        val minRunMovingS: Double = 20.0,
        /** Lifts gain height at least this fast while running; slower is hiking or skinning. */
        val minLiftClimbMps: Double = 0.3,
        /** Climb rate is measured this far to each side of a moment. */
        val climbHalfWindowMs: Long = 30_000L,
        val offsetHalfWindowMs: Long = 10 * 60_000L,
        val offsetGridMs: Long = 60_000L,
        /** A gap before a lift longer than this is a break (lunch), not a queue. */
        val maxWaitS: Double = 30 * 60.0,
    )

    fun analyze(
        gps: List<GpsFix>,
        baro: List<PressureSample> = emptyList(),
        jumps: List<Jump> = emptyList(),
        motion: List<MotionSample> = emptyList(),
        cfg: Config = Config(),
    ): SessionSummary {
        val fixes = gps
            .filter { it.accuracyM < 0 || it.accuracyM <= cfg.maxAccuracyM }
            .sortedBy { it.tMs }
            .distinctBy { it.tMs }
        if (fixes.size < 2) return SessionSummary.empty(gps.firstOrNull()?.tMs ?: 0L)

        val speeds = cleanSpeeds(fixes, cfg)
        val (alts, source) = fuseAltitude(fixes, baro.sortedBy { it.tMs }, cfg)
        val track = fixes.indices.map { i ->
            TrackPoint(fixes[i].tMs, fixes[i].lat, fixes[i].lon, alts[i], speeds[i])
        }

        val legs = withWaits(segment(track, cfg).mapNotNull { (a, b) -> buildLeg(track, a, b, jumps, cfg) }, cfg)
        return SessionSummary(
            fixes.first().tMs, fixes.last().tMs, legs, track, source,
            TurnDetector.detect(motion, track, jumps), ForceTrace.of(motion), airs = jumps,
            falls = WipeoutDetector.detect(motion, track, legs.filter { it.type == LegType.RUN }),
        )
    }

    /** Queue time = gap between the previous leg's end and the lift's trimmed start. */
    private fun withWaits(legs: List<Leg>, cfg: Config): List<Leg> = legs.mapIndexed { i, leg ->
        if (leg.type != LegType.LIFT || i == 0) return@mapIndexed leg
        val gap = (leg.startMs - legs[i - 1].endMs) / 1000.0
        if (gap in 0.0..cfg.maxWaitS) leg.copy(waitS = gap) else leg
    }

    // ---- speed ---------------------------------------------------------------------------

    internal fun cleanSpeeds(fixes: List<GpsFix>, cfg: Config): DoubleArray {
        val n = fixes.size
        val raw = DoubleArray(n) { i ->
            val f = fixes[i]
            if (f.speedMps >= 0) f.speedMps else {
                // Centered difference from positions.
                val a = fixes[maxOf(0, i - 1)]
                val b = fixes[minOf(n - 1, i + 1)]
                val dt = (b.tMs - a.tMs) / 1000.0
                if (dt > 0) Geo.distanceM(a.lat, a.lon, b.lat, b.lon) / dt else 0.0
            }
        }
        // Kill single-sample spikes, then hard-cap anything still absurd.
        val med = Filters.runningMedian(raw, 1)
        return DoubleArray(n) { i -> if (med[i] > cfg.maxSpeedMps) 0.0 else med[i] }
    }

    // ---- altitude ------------------------------------------------------------------------

    internal fun fuseAltitude(
        fixes: List<GpsFix>,
        baro: List<PressureSample>,
        cfg: Config,
    ): Pair<DoubleArray, AltitudeSource> {
        val n = fixes.size
        val gpsAlt = interpolateNaN(DoubleArray(n) { fixes[it].altM })

        if (baro.size < 10) {
            if (gpsAlt.all { it.isNaN() }) return DoubleArray(n) { 0.0 } to AltitudeSource.GPS
            // Windows in time (≈5 s median, ≈9 s average), so faster GPS rates smooth the same.
            val perS = samplesPerSecond(fixes)
            val smooth = Filters.movingAverage(
                Filters.runningMedian(gpsAlt, maxOf(2, (2 * perS).toInt())),
                maxOf(4, (4 * perS).toInt()),
            )
            return smooth to AltitudeSource.GPS
        }

        val bt = LongArray(baro.size) { baro[it].tMs }
        val bAlt = Filters.movingAverage(DoubleArray(baro.size) { Geo.pressureToAltM(baro[it].hPa) }, 2)
        val baroAtFix = DoubleArray(n) { Filters.interp(bt, bAlt, fixes[it].tMs) }

        // GPS-minus-baro offsets from fixes good enough to anchor on.
        val offT = ArrayList<Long>()
        val offV = ArrayList<Double>()
        for (i in 0 until n) {
            val f = fixes[i]
            if (f.altM.isNaN()) continue
            val acc = if (f.vAccuracyM >= 0) f.vAccuracyM else f.accuracyM
            if (acc >= 0 && acc > cfg.anchorAccuracyM) continue
            offT.add(f.tMs)
            offV.add(f.altM - baroAtFix[i])
        }
        if (offT.isEmpty()) return baroAtFix to AltitudeSource.BAROMETER

        // Rolling median of the offset on a coarse grid tracks weather drift without GPS noise.
        val t0 = fixes.first().tMs
        val t1 = fixes.last().tMs
        val gridT = ArrayList<Long>()
        val gridV = ArrayList<Double>()
        val ot = offT.toLongArray()
        val ov = offV.toDoubleArray()
        var lo = 0
        var hi = 0
        var t = t0
        while (true) {
            while (lo < ot.size && ot[lo] < t - cfg.offsetHalfWindowMs) lo++
            while (hi < ot.size && ot[hi] <= t + cfg.offsetHalfWindowMs) hi++
            if (hi > lo) {
                gridT.add(t)
                gridV.add(Filters.median(ov, lo, hi))
            }
            if (t >= t1) break
            t = minOf(t + cfg.offsetGridMs, t1)
        }
        if (gridT.isEmpty()) {
            val m = Filters.median(ov, 0, ov.size)
            return DoubleArray(n) { baroAtFix[it] + m } to AltitudeSource.BAROMETER
        }
        val gt = gridT.toLongArray()
        val gv = gridV.toDoubleArray()
        return DoubleArray(n) { baroAtFix[it] + Filters.interp(gt, gv, fixes[it].tMs) } to AltitudeSource.BAROMETER
    }

    /** Median fix rate (Hz), from the median gap between fixes. */
    internal fun samplesPerSecond(fixes: List<GpsFix>): Double {
        if (fixes.size < 3) return 1.0
        val gaps = DoubleArray(fixes.size - 1) { (fixes[it + 1].tMs - fixes[it].tMs).toDouble() }
        val med = Filters.median(gaps, 0, gaps.size)
        return if (med > 0) (1000.0 / med).coerceIn(0.2, 20.0) else 1.0
    }

    private fun interpolateNaN(x: DoubleArray): DoubleArray {
        val idx = x.indices.filter { !x[it].isNaN() }
        if (idx.isEmpty()) return x
        val ts = LongArray(idx.size) { idx[it].toLong() }
        val vs = DoubleArray(idx.size) { x[idx[it]] }
        return DoubleArray(x.size) { if (x[it].isNaN()) Filters.interp(ts, vs, it.toLong()) else x[it] }
    }

    // ---- segmentation --------------------------------------------------------------------

    /** Zigzag pivots → index pairs of consecutive legs. */
    internal fun segment(track: List<TrackPoint>, cfg: Config): List<Pair<Int, Int>> {
        val n = track.size
        if (n < 2) return emptyList()
        val alt = DoubleArray(n) { track[it].altM }
        val pivots = arrayListOf(0)
        var dir = 0
        var ext = 0
        var lo = 0
        var hi = 0
        for (i in 1 until n) {
            val a = alt[i]
            when (dir) {
                0 -> {
                    if (a < alt[lo]) lo = i
                    if (a > alt[hi]) hi = i
                    if (alt[hi] - alt[lo] >= cfg.pivotM) {
                        // Start the first leg at whichever extreme came first.
                        if (lo < hi) { pivots[0] = lo; dir = 1; ext = hi } else { pivots[0] = hi; dir = -1; ext = lo }
                        if (pivots[0] != 0) pivots.add(0, 0)
                    }
                }
                1 -> if (a > alt[ext]) ext = i else if (alt[ext] - a >= cfg.pivotM) {
                    pivots.add(ext); dir = -1; ext = i
                }
                -1 -> if (a < alt[ext]) ext = i else if (a - alt[ext] >= cfg.pivotM) {
                    pivots.add(ext); dir = 1; ext = i
                }
            }
        }
        if (dir == 0) return emptyList()
        if (ext != pivots.last()) pivots.add(ext)
        if (pivots.last() != n - 1) pivots.add(n - 1)
        return pivots.zipWithNext().filter { (a, b) -> b > a }
    }

    private fun buildLeg(
        track: List<TrackPoint>,
        a: Int,
        b: Int,
        jumps: List<Jump>,
        cfg: Config,
    ): Leg? {
        val rise = track[b].altM - track[a].altM
        if (abs(rise) < cfg.pivotM) return null // leading/trailing stub

        return if (rise < 0) {
            // Run: trim standing around at the top / queueing at the bottom.
            var s = a
            while (s < b && track[s].speedMps < cfg.runTrimSpeedMps) s++
            var e = b
            while (e > s && track[e].speedMps < cfg.runTrimSpeedMps) e--
            if (e <= s) return null
            val st = stats(track, s, e, cfg)
            if (st.movingS < cfg.minRunMovingS) return null
            val startMs = track[s].tMs
            val endMs = track[e].tMs
            Leg(
                LegType.RUN, startMs, endMs, track[s].altM, track[e].altM,
                st.distanceM, st.maxSpeed, st.movingS,
                jumps.filter { it.takeoffMs in startMs..endMs },
            )
        } else {
            // Lift: trim the queue (before it starts climbing) and the top dismount.
            val base = track[a].altM
            val top = track[b].altM
            var s = a
            while (s < b && track[s + 1].altM < base + 5.0) s++
            var e = b
            while (e > s && track[e - 1].altM > top - 5.0) e--
            val dur = (track[e].tMs - track[s].tMs) / 1000.0
            val avgRate = if (dur > 0) (track[e].altM - track[s].altM) / dur else 0.0
            // The average alone can't tell a hike from a lift with a long line or a stoppage in it.
            val (fastFrom, fastShare) = fastClimb(track, a, b, cfg)
            val lift = avgRate >= cfg.minLiftClimbMps || fastShare >= 0.5
            if (lift && fastFrom >= 0) {
                // A line a little above the lowest point is still a line: start where the lift starts.
                var r = fastFrom
                while (r < e && track[r + 1].altM < track[fastFrom].altM + 5.0) r++
                if (r > s && r < e && track[r].altM - track[s].altM < cfg.pivotM) s = r
            }
            val st = stats(track, s, e, cfg)
            Leg(
                if (lift) LegType.LIFT else LegType.CLIMB,
                track[s].tMs, track[e].tMs, track[s].altM, track[e].altM,
                st.distanceM, st.maxSpeed, st.movingS, emptyList(),
            )
        }
    }

    /** Where between [a] and [b] it first climbs at lift speed (-1 = never), and how much of the rise was that fast. */
    private fun fastClimb(track: List<TrackPoint>, a: Int, b: Int, cfg: Config): Pair<Int, Double> {
        var first = -1
        var fast = 0.0
        var lo = a
        var hi = a
        for (i in a until b) {
            while (track[lo].tMs < track[i].tMs - cfg.climbHalfWindowMs) lo++
            while (hi < b && track[hi].tMs < track[i].tMs + cfg.climbHalfWindowMs) hi++
            val dt = (track[hi].tMs - track[lo].tMs) / 1000.0
            if (dt <= 0 || (track[hi].altM - track[lo].altM) / dt < cfg.minLiftClimbMps) continue
            if (first < 0) first = i
            fast += track[i + 1].altM - track[i].altM
        }
        return first to fast / (track[b].altM - track[a].altM)
    }

    /** A leg of [type] over [startMs]..[endMs] of [track], with its stats recomputed (for edits). */
    internal fun legFrom(
        track: List<TrackPoint>, type: LegType, startMs: Long, endMs: Long, jumps: List<Jump>, waitS: Double = 0.0, cfg: Config = Config(),
    ): Leg? {
        val s = track.indexOfFirst { it.tMs >= startMs }
        val e = track.indexOfLast { it.tMs <= endMs }
        if (s < 0 || e <= s) return null
        val st = stats(track, s, e, cfg)
        return Leg(
            type, track[s].tMs, track[e].tMs, track[s].altM, track[e].altM, st.distanceM, st.maxSpeed, st.movingS,
            if (type == LegType.RUN) jumps.filter { it.takeoffMs in track[s].tMs..track[e].tMs } else emptyList(), waitS,
        )
    }

    private class Stats(val distanceM: Double, val maxSpeed: Double, val movingS: Double)

    private fun stats(track: List<TrackPoint>, s: Int, e: Int, cfg: Config): Stats {
        var dist = 0.0
        var moving = 0.0
        var top = 0.0
        for (i in s..e) top = max(top, track[i].speedMps)
        for (i in s + 1..e) {
            val p = track[i - 1]
            val q = track[i]
            val dt = (q.tMs - p.tMs) / 1000.0
            if (dt <= 0 || dt > 10) continue
            val v = (p.speedMps + q.speedMps) / 2
            if (v < cfg.movingSpeedMps) continue
            val d = Geo.distanceM(p.lat, p.lon, q.lat, q.lon)
            if (d / dt > cfg.maxSpeedMps * 1.2) continue // position glitch
            dist += d
            moving += dt
        }
        return Stats(dist, top, moving)
    }
}
