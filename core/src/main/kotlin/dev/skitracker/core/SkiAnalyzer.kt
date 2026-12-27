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
 *  4. Trim each leg: a ride is the stretch at the lift's own steady pace along its line, a run goes
 *     from the last stop before heading down to the first stop at the bottom. Tuned on a real day.
 *  5. Compute per-leg stats, attach jumps.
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
        /** A run must still drop this much once trimmed: a walk down from the car isn't one. */
        val minRunDropM: Double = 15.0,
        /** Standing still: slower than this, for at least [stopS]. */
        val stopSpeedMps: Double = 1.0,
        val stopS: Double = 10.0,
        /** How far you may drift about on the flat at the top or bottom before it's part of the run. */
        val flatM: Double = 100.0,
        /** No lift is ridden in less time. */
        val minLiftS: Double = 45.0,
        /** Lifts go straight: ground covered over distance gained, at most. Roads wind. */
        val maxBend: Double = 1.3,
        /** A ride keeps to the lift's line within this, GPS error included, */
        val lineM: Double = 15.0,
        /** and to its pace within these shares. */
        val paceLow: Double = 0.6,
        val paceHigh: Double = 1.5,
        /** How long the level stretch at either end of a lift can take. */
        val levelMs: Long = 150_000L,
        /** Seconds with a knock above this are footsteps: nearly all of them on foot, hardly any on a lift. */
        val stepG: Double = 1.3,
        val walkShare: Double = 0.6,
        val rideShare: Double = 0.3,
        /** Magic carpets are short and slow. */
        val maxCarpetS: Double = 600.0,
        val maxCarpetMps: Double = 3.0,
        /** Climb rate is measured this far to each side of a moment. */
        val climbHalfWindowMs: Long = 30_000L,
        val offsetHalfWindowMs: Long = 10 * 60_000L,
        val offsetGridMs: Long = 60_000L,
        /** A gap before a lift longer than this is a break (lunch), not a queue. */
        val maxWaitS: Double = 30 * 60.0,
        /** Less air than this is a hop over a bump (0.3 s = 11 cm), not a jump. */
        val minAirS: Double = 0.3,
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

        val real = jumps.filter { it.airtimeS >= cfg.minAirS }
        val legs = withWaits(legs(track, real, Steps(motion, cfg), cfg), cfg)
        return SessionSummary(
            fixes.first().tMs, fixes.last().tMs, legs, track, source,
            // A hop's landing spoils a turn's force as much as a jump's.
            TurnDetector.detect(motion, track, jumps), ForceTrace.of(motion), airs = real,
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

    /** Footsteps, from the hardest knock in each second. */
    private class Steps(motion: List<MotionSample>, val cfg: Config) {
        private val sec = LongArray(motion.size)
        private val step = BooleanArray(motion.size)
        private var n = 0

        init {
            for (m in motion) {
                val t = m.tMs / 1000
                if (n > 0 && t < sec[n - 1]) continue
                if (n == 0 || t != sec[n - 1]) sec[n++] = t
                if (m.peakG > cfg.stepG) step[n - 1] = true
            }
        }

        /** Share of the seconds between two times with a step in them; NaN if mostly unknown. */
        fun share(fromMs: Long, toMs: Long): Double {
            var i = sec.binarySearch(fromMs / 1000, 0, n).let { if (it < 0) -it - 1 else it }
            var all = 0
            var hit = 0
            while (i < n && sec[i] <= toMs / 1000) { all++; if (step[i]) hit++; i++ }
            return if (all < (toMs - fromMs) / 2000.0 || all == 0) Double.NaN else hit.toDouble() / all
        }
    }

    /** A leg before its stats: track indexes, both included. */
    private class Draft(val type: LegType, var s: Int, var e: Int, val a: Int, val b: Int)

    private fun legs(track: List<TrackPoint>, jumps: List<Jump>, steps: Steps, cfg: Config): List<Leg> {
        val drafts = segment(track, cfg).mapNotNull { (a, b) ->
            val rise = track[b].altM - track[a].altM
            when {
                abs(rise) < cfg.pivotM -> null // leading/trailing stub
                rise < 0 -> Draft(LegType.RUN, a, b, a, b)
                else -> climb(track, a, b, steps, cfg)
            }
        }
        for (d in drafts) if (d.type == LegType.LIFT) level(track, d, cfg)
        return drafts.mapIndexedNotNull { i, d ->
            if (d.type == LegType.RUN) {
                // A ride can begin before the lowest point and end after the highest one.
                val lo = drafts.getOrNull(i - 1)?.let { maxOf(d.a, it.e + 1) } ?: d.a
                val hi = drafts.getOrNull(i + 1)?.let { minOf(d.b, it.s - 1) } ?: d.b
                if (!trimRun(track, d, lo, hi, cfg)) return@mapIndexedNotNull null
            }
            val st = stats(track, d.s, d.e, cfg)
            if (d.type == LegType.RUN && st.movingS < cfg.minRunMovingS) return@mapIndexedNotNull null
            val from = track[d.s]
            val to = track[d.e]
            Leg(
                d.type, from.tMs, to.tMs, from.altM, to.altM, st.distanceM, st.maxSpeed, st.movingS,
                if (d.type == LegType.RUN) jumps.filter { it.takeoffMs in from.tMs..to.tMs } else emptyList(),
            )
        }
    }

    /** Sets a run's ends: without the standing around at the top and the bottom. False if no run is left. */
    private fun trimRun(track: List<TrackPoint>, d: Draft, lo: Int, hi: Int, cfg: Config): Boolean {
        var s = lo
        while (s < hi && track[s].speedMps < cfg.runTrimSpeedMps) s++
        var e = hi
        while (e > s && track[e].speedMps < cfg.runTrimSpeedMps) e--
        if (e <= s) return false
        // Gliding off the lift and then waiting at the top is not the run yet...
        val top = track[s].altM
        var away = s
        while (away < e && track[away].altM > top - 5.0) away++
        lastStop(track, s, away, cfg)?.let { (_, end) ->
            if (gone(track, s, end) < cfg.flatM) {
                s = end
                while (s < e && track[s].speedMps < cfg.runTrimSpeedMps) s++
            }
        }
        // ...and shuffling about at the bottom not any more.
        val base = track[e].altM
        var down = e
        while (down > s && track[down].altM < base + 5.0) down--
        firstStop(track, down, e, cfg)?.let { (start, _) ->
            if (gone(track, start, e) < cfg.flatM) {
                e = start
                while (e > s && track[e].speedMps < cfg.runTrimSpeedMps) e--
            }
        }
        d.s = s
        d.e = e
        return e > s && track[s].altM - track[e].altM >= cfg.minRunDropM
    }

    /** Ground covered from [a] to [b], leaving out GPS wandering about while you stand. */
    private fun gone(track: List<TrackPoint>, a: Int, b: Int): Double = (a + 1..b).sumOf { i ->
        if (track[i].speedMps < 0.5) 0.0
        else Geo.distanceM(track[i - 1].lat, track[i - 1].lon, track[i].lat, track[i].lon)
    }

    /** Index pairs of the stops between [a] and [b], in order. */
    private fun stops(track: List<TrackPoint>, a: Int, b: Int, cfg: Config): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        var i = a
        while (i <= b) {
            if (track[i].speedMps >= cfg.stopSpeedMps) { i++; continue }
            var j = i
            while (j < b && track[j + 1].speedMps < cfg.stopSpeedMps) j++
            if (track[j].tMs - track[i].tMs >= cfg.stopS * 1000) out += i to j
            i = j + 1
        }
        return out
    }

    private fun firstStop(track: List<TrackPoint>, a: Int, b: Int, cfg: Config) = stops(track, a, b, cfg).firstOrNull()
    private fun lastStop(track: List<TrackPoint>, a: Int, b: Int, cfg: Config) = stops(track, a, b, cfg).lastOrNull()

    /** What a way up from [a] to [b] was: a lift, a hike, or neither (a car, for one). */
    private fun climb(track: List<TrackPoint>, a: Int, b: Int, steps: Steps, cfg: Config): Draft? {
        // Trim the queue (before it starts climbing) and the top dismount.
        val base = track[a].altM
        val top = track[b].altM
        var s = a
        while (s < b && track[s + 1].altM < base + 5.0) s++
        var e = b
        while (e > s && track[e - 1].altM > top - 5.0) e--
        // On foot from the car to the lift, uphill: the ride starts where the footsteps end.
        val foot = s
        while (s < e && steps.share(track[s].tMs, track[s].tMs + 30_000) >= cfg.walkShare) s++
        if (track[e].altM - track[s].altM < cfg.pivotM - 10) return Draft(LegType.CLIMB, foot, e, a, b)
        if (s > foot) s = minOf(e, s + 1)

        val dur = (track[e].tMs - track[s].tMs) / 1000.0
        val avgRate = if (dur > 0) (track[e].altM - track[s].altM) / dur else 0.0
        // The average alone can't tell a hike from a lift with a long line or a stoppage in it.
        val (fastFrom, fastShare) = fastClimb(track, a, b, cfg)
        // A carpet is as slow as walking, but without the steps. (Skinning is quiet too, but takes far longer.)
        val gone = Geo.distanceM(track[s].lat, track[s].lon, track[e].lat, track[e].lon)
        val carried = steps.share(track[s].tMs, track[e].tMs) < cfg.rideShare &&
            dur <= cfg.maxCarpetS && gone <= dur * cfg.maxCarpetMps
        if (avgRate < cfg.minLiftClimbMps && fastShare < 0.5 && !carried) return Draft(LegType.CLIMB, foot, e, a, b)
        if (fastFrom >= s) {
            // A line a little above the lowest point is still a line: start where the lift starts.
            var r = fastFrom
            while (r < e && track[r + 1].altM < track[fastFrom].altM + 5.0) r++
            if (r > s && r < e && track[r].altM - track[s].altM < cfg.pivotM) s = r
        }
        // A drive up to the lift: keep the straight part at the end, if that's a ride by itself.
        if (bend(track, s, e) > cfg.maxBend) {
            s = straightFrom(track, s, e, cfg)
            if (track[e].altM - track[s].altM < cfg.pivotM) return null
            // Parked or in line at the start of it: that's not the ride.
            val low = track[s].altM
            while (s < e && track[s + 1].altM < low + 5.0) s++
        }
        if (track[e].tMs - track[s].tMs < cfg.minLiftS * 1000) return null
        return Draft(LegType.LIFT, s, e, a, b)
    }

    /** Points at least 10 m apart, so that GPS wandering about during a stop adds no distance. */
    private fun bend(track: List<TrackPoint>, a: Int, b: Int): Double {
        var last = a
        var path = 0.0
        for (i in a + 1..b) {
            val d = Geo.distanceM(track[last].lat, track[last].lon, track[i].lat, track[i].lon)
            if (d >= 10 || i == b) { path += d; last = i }
        }
        val gain = Geo.distanceM(track[a].lat, track[a].lon, track[b].lat, track[b].lon)
        // Without real movement (no usable positions) there's nothing to judge.
        return if (path < 50) 1.0 else path / maxOf(gain, 1.0)
    }

    /** Local metres (east, north) of [p] as seen from [o]. */
    private fun rel(o: TrackPoint, p: TrackPoint) =
        (p.lon - o.lon) * 111_320.0 * kotlin.math.cos(Math.toRadians(o.lat)) to (p.lat - o.lat) * 111_320.0

    /** Unit vector from [a] to [b], or null if they're too close to tell. */
    private fun heading(a: TrackPoint, b: TrackPoint): Pair<Double, Double>? {
        val (x, y) = rel(a, b)
        val d = kotlin.math.hypot(x, y)
        return if (d < 20) null else x / d to y / d
    }

    /** Where the straight line that ends at [e] begins, not before [s]. */
    private fun straightFrom(track: List<TrackPoint>, s: Int, e: Int, cfg: Config): Int {
        var m = e
        while (m > s && track[e].tMs - track[m].tMs < 60_000) m--
        val (ux, uy) = heading(track[m], track[e]) ?: return e
        var i = e
        while (i > s) {
            val (x, y) = rel(track[e], track[i - 1])
            // Lines a little off true drift apart with distance.
            if (abs(x * uy - y * ux) > cfg.lineM + 0.05 * kotlin.math.hypot(x, y)) break
            i--
        }
        return i
    }

    /** Stretches a ride over the level parts of the lift at both ends: same line, same pace. */
    private fun level(track: List<TrackPoint>, d: Draft, cfg: Config) {
        val s0 = d.s
        val e0 = d.e
        d.s = follow(track, s0, e0, -1, cfg)
        d.e = follow(track, e0, s0, 1, cfg)
    }

    private fun follow(track: List<TrackPoint>, end: Int, other: Int, step: Int, cfg: Config): Int {
        // Line and pace from the ride's first (or last) minute.
        var m = end
        while (m != other && abs(track[m].tMs - track[end].tMs) < 60_000) m -= step
        val (ux, uy) = heading(track[m], track[end]) ?: return end
        val v = (minOf(m, end)..maxOf(m, end)).map { track[it].speedMps }.sorted().let { it[it.size / 2] }
        if (v < cfg.stopSpeedMps) return end
        var good = end
        var far = 0.0
        var i = end + step
        while (i in track.indices && abs(track[i].tMs - track[end].tMs) <= cfg.levelMs) {
            val (x, y) = rel(track[end], track[i])
            val along = x * ux + y * uy
            val ok = track[i].speedMps in v * cfg.paceLow..v * cfg.paceHigh && abs(x * uy - y * ux) <= cfg.lineM && along >= far - 3
            if (ok) { good = i; far = maxOf(far, along) } else if (abs(track[i].tMs - track[good].tMs) > 4_000) break
            i += step
        }
        return good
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
