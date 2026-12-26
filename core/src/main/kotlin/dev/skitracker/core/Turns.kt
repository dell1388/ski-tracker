package dev.skitracker.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

/** One ski or board turn. An estimate from the phone, not from the skis. */
data class Turn(
    val startMs: Long,
    val endMs: Long,
    val left: Boolean,
    /** How far the heading swung, degrees. */
    val headingDeg: Double,
    /** Strongest smoothed g-force in the turn. */
    val peakG: Double,
    val speedMps: Double,
    /** Slope around the turn, degrees. */
    val pitchDeg: Double,
    /** A jump landing is mixed into this turn, so its force isn't the turn's own. */
    val landing: Boolean = false,
) {
    val durationS: Double get() = (endMs - startMs) / 1000.0
    /** Radius of a circle with this much travel and swing. */
    val radiusM: Double get() = if (headingDeg > 0) speedMps * durationS / Math.toRadians(headingDeg) else 0.0
}

/** Strongest smoothed force and hardest knock per second; small enough to keep for a whole season. */
class ForceTrace(val tMs: LongArray, val loadG: FloatArray, val peakG: FloatArray) {
    val size: Int get() = tMs.size
    val isEmpty: Boolean get() = tMs.isEmpty()

    /** Index range covering [startMs]..[endMs]. */
    fun range(startMs: Long, endMs: Long): IntRange {
        fun lower(t: Long): Int {
            var lo = 0; var hi = tMs.size
            while (lo < hi) { val m = (lo + hi) / 2; if (tMs[m] < t) lo = m + 1 else hi = m }
            return lo
        }
        return lower(startMs) until lower(endMs + 1)
    }

    companion object {
        val EMPTY = ForceTrace(LongArray(0), FloatArray(0), FloatArray(0))

        fun of(motion: List<MotionSample>): ForceTrace {
            val t = ArrayList<Long>(); val l = ArrayList<Float>(); val p = ArrayList<Float>()
            for (m in motion) {
                val sec = m.tMs / 1000 * 1000
                if (t.isNotEmpty() && t.last() == sec) {
                    val i = t.size - 1
                    l[i] = maxOf(l[i], m.loadG.toFloat()); p[i] = maxOf(p[i], m.peakG.toFloat())
                } else { t += sec; l += m.loadG.toFloat(); p += m.peakG.toFloat() }
            }
            return ForceTrace(t.toLongArray(), l.toFloatArray(), p.toFloatArray())
        }
    }
}

/**
 * Finds turns in the heading (summed turning rate): each swing from one extreme to the next is
 * a turn, the way altitude reversals split runs from lifts. A swing must reverse by
 * [Config.pivotDeg] to count, so wobble doesn't.
 *
 * Not counted: anything slower than walking-fast, on the flat (skating) or uphill (lifts),
 * in the air (spins), or too long and gentle to be more than the trail bending.
 */
object TurnDetector {

    data class Config(
        val pivotDeg: Double = 15.0,
        val minPeakDps: Double = 12.0,
        /** The turn runs while the rate is at least this share of its peak. */
        val activeShare: Double = 0.2,
        /** Shortest and longest time the turn is active. */
        val minS: Double = 0.2,
        val maxS: Double = 10.0,
        /** Straight stretches longer than this split two turns the same way. */
        val straightS: Double = 1.0,
        val minSpeedMps: Double = 3.0,
        val minPitchDeg: Double = 2.5,
        val pitchWindowMs: Long = 6_000,
        val gapMs: Long = 700,
        val landingMs: Long = 800,
    )

    fun detect(motion: List<MotionSample>, track: List<TrackPoint>, jumps: List<Jump> = emptyList(), cfg: Config = Config()): List<Turn> {
        if (motion.size < 5 || track.size < 2) return emptyList()
        val tt = LongArray(track.size) { track[it].tMs }
        val alt = DoubleArray(track.size) { track[it].altM }
        val spd = DoubleArray(track.size) { track[it].speedMps }
        val travel = DoubleArray(track.size)
        for (i in 1 until track.size) {
            val dt = (tt[i] - tt[i - 1]) / 1000.0
            travel[i] = travel[i - 1] + if (dt in 0.0..10.0) (spd[i] + spd[i - 1]) / 2 * dt else 0.0
        }
        fun at(v: DoubleArray, t: Long) = Filters.interp(tt, v, t)

        val out = ArrayList<Turn>()
        var a = 0
        while (a < motion.size) {
            // A slice without a turning rate is a hole, not the start of a stretch: what follows it still counts.
            if (motion[a].yawDps.isNaN()) { a++; continue }
            var b = a
            while (b + 1 < motion.size && motion[b + 1].tMs - motion[b].tMs in 1..cfg.gapMs && !motion[b + 1].yawDps.isNaN()) b++
            if (b - a >= 4) out += stretch(motion.subList(a, b + 1), cfg)
            a = b + 1
        }
        return out.mapNotNull { t ->
            val mid = (t.startMs + t.endMs) / 2
            if (mid < tt.first() || mid > tt.last()) return@mapNotNull null
            val v = at(spd, mid)
            if (v < cfg.minSpeedMps) return@mapNotNull null
            val w = cfg.pitchWindowMs / 2
            val gone = at(travel, mid + w) - at(travel, mid - w)
            val drop = at(alt, mid - w) - at(alt, mid + w)
            val pitch = if (gone > 5) Math.toDegrees(kotlin.math.asin((drop / gone).coerceIn(-1.0, 1.0))) else 0.0
            if (pitch < cfg.minPitchDeg) return@mapNotNull null
            if (jumps.any { mid in it.takeoffMs..it.landMs }) return@mapNotNull null
            val landing = jumps.any { it.landMs + cfg.landingMs >= t.startMs && it.landMs <= t.endMs }
            t.copy(speedMps = v, pitchDeg = pitch, landing = landing)
        }
    }

    /** Turns in one unbroken stretch, before checking where they happened. */
    private fun stretch(m: List<MotionSample>, cfg: Config): List<Turn> {
        val n = m.size
        val yaw = Filters.movingAverage(DoubleArray(n) { m[it].yawDps }, 1)
        val head = DoubleArray(n)
        for (i in 1 until n) head[i] = head[i - 1] + (yaw[i] + yaw[i - 1]) / 2 * (m[i].tMs - m[i - 1].tMs) / 1000.0

        val pivots = arrayListOf(0)
        var dir = 0; var ext = 0; var lo = 0; var hi = 0
        for (i in 1 until n) {
            val h = head[i]
            when (dir) {
                0 -> {
                    if (h < head[lo]) lo = i
                    if (h > head[hi]) hi = i
                    if (head[hi] - head[lo] >= cfg.pivotDeg) {
                        if (lo < hi) { pivots[0] = lo; dir = 1; ext = hi } else { pivots[0] = hi; dir = -1; ext = lo }
                    }
                }
                1 -> if (h > head[ext]) ext = i else if (head[ext] - h >= cfg.pivotDeg) { pivots += ext; dir = -1; ext = i }
                else -> if (h < head[ext]) ext = i else if (h - head[ext] >= cfg.pivotDeg) { pivots += ext; dir = 1; ext = i }
            }
        }
        if (dir == 0) return emptyList()
        if (ext != pivots.last()) pivots += ext

        val out = ArrayList<Turn>()
        for ((p, q) in pivots.zipWithNext()) {
            val sign = if (head[q] > head[p]) 1 else -1
            val top = (p..q).maxOf { yaw[it] * sign }
            if (top < cfg.minPeakDps) continue
            val floor = top * cfg.activeShare
            var s = -1; var e = -1
            fun close() {
                if (s < 0) return
                val swing = abs(head[e] - head[s])
                val dur = (m[e].tMs - m[s].tMs) / 1000.0
                val rate = (s..e).maxOf { yaw[it] * sign }
                if (swing >= cfg.pivotDeg * 0.8 && rate >= cfg.minPeakDps && dur in cfg.minS..cfg.maxS) {
                    // Linked turns meet where the heading reverses, so run each out to there if it's close.
                    val reach = (dur * 0.25 + 0.3) * 1000
                    val from = if (m[s].tMs - m[p].tMs <= reach) p else s
                    val to = if (m[q].tMs - m[e].tMs <= reach) q else e
                    out += Turn(m[from].tMs, m[to].tMs, sign > 0, abs(head[to] - head[from]), (s..e).maxOf { m[it].loadG }, 0.0, 0.0)
                }
                s = -1
            }
            for (i in p..q) {
                if (yaw[i] * sign < floor) continue
                if (s >= 0 && (m[i].tMs - m[e].tMs) / 1000.0 > cfg.straightS) close()
                if (s < 0) s = i
                e = i
            }
            close()
        }
        return out
    }
}

/** Turn and force numbers for one run or a whole day. All estimates. */
data class TurnStats(
    val turns: List<Turn>,
    val hardestKnockG: Double,
) {
    val count: Int get() = turns.size
    val left: List<Turn> get() = turns.filter { it.left }
    val right: List<Turn> get() = turns.filter { !it.left }
    private val clean: List<Turn> get() = turns.filter { !it.landing }
    val avgDurationS: Double get() = turns.avg { it.durationS }
    val avgRadiusM: Double get() = turns.map { it.radiusM }.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
    /** Average over turns of each one's strongest force. */
    val avgTurnG: Double get() = clean.avg { it.peakG }
    val strongest: Turn? get() = clean.maxByOrNull { it.peakG }
    val strongestG: Double get() = strongest?.peakG ?: 0.0
    /** 0..1: how alike each turn's length is to the one before it. NaN with too few turns. */
    val rhythm: Double get() = rhythm(turns)

    companion object {
        private inline fun List<Turn>.avg(f: (Turn) -> Double) = if (isEmpty()) 0.0 else sumOf(f) / size

        fun rhythm(turns: List<Turn>): Double {
            val diffs = turns.zipWithNext()
                .filter { (a, b) -> b.startMs - a.endMs < 1500 && a.left != b.left }
                .map { (a, b) -> abs(b.durationS - a.durationS) / ((a.durationS + b.durationS) / 2) }
            if (diffs.size < 5) return Double.NaN
            return (1 - diffs.average()).coerceIn(0.0, 1.0)
        }

        fun of(s: SessionSummary, startMs: Long, endMs: Long): TurnStats {
            val r = s.force.range(startMs, endMs)
            // Landings have their own number (landing g).
            val js = s.jumps
            var knock = 0.0
            for (i in r) {
                val t = s.force.tMs[i]
                if (js.any { t + 1000 >= it.takeoffMs && t <= it.landMs + 1000 }) continue
                knock = maxOf(knock, s.force.peakG[i].toDouble())
            }
            return TurnStats(s.turns.filter { (it.startMs + it.endMs) / 2 in startMs..endMs }, knock)
        }

        fun of(s: SessionSummary, leg: Leg): TurnStats = of(s, leg.startMs, leg.endMs)

        /** Every run of the day together. */
        fun ofDay(s: SessionSummary): TurnStats {
            val per = s.runs.map { of(s, it) }
            return TurnStats(per.flatMap { it.turns }, per.maxOfOrNull { it.hardestKnockG } ?: 0.0)
        }
    }
}
