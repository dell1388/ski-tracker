package dev.skitracker.core

/** A fall, as far as a phone can tell: a hard jolt while moving, then no more moving for a while. */
data class Wipeout(
    /** When the jolt hit. */
    val tMs: Long,
    /** Speed going into it. */
    val speedMps: Double,
    /** The hardest knock between the jolt and coming to rest. */
    val joltG: Double,
    /** From coming to rest until moving off again, or until the recording ends. */
    val stoppedS: Double,
)

/**
 * Finds [Wipeout]s in the stored motion slices and the track, so days recorded before this existed
 * get theirs too. A jolt counts when all of these hold:
 *  - it's hard, and stands out from the bumps of that same day's skiing (how hard those feel
 *    depends on the snow, the pocket and the phone),
 *  - it hits while moving, so dropping the phone or sitting down after a stop doesn't count,
 *  - the speed breaks down right after it, so a mogul or a landing that's skied out doesn't count,
 *  - and then there's no movement for [Config.stillS].
 *
 * No real fall has been looked at yet: every number in [Config] is a guess to tune with raw logs.
 */
object WipeoutDetector {

    data class Config(
        /** Weakest jolt that can be a fall: g over the smoothed force, or every hard carve would be one. */
        val minJoltG: Double = 2.5,
        /** ...and it must be this many times the day's own hard bumps, */
        val standOut: Double = 1.5,
        /** which are the per-second knocks at this share of all of them, */
        val bumpShare: Double = 0.98,
        /** known once there's this much skiing to go by, so that a fall can't hide itself. */
        val minBumpS: Int = 300,
        /** Never ask for more than this: phones stop measuring somewhere between 4 and 16 g. */
        val maxNeedG: Double = 5.0,
        val minSpeedMps: Double = 3.0,
        /** GPS and motion readings can be this far apart in time. */
        val slackMs: Long = 1_000,
        /** The speed must fall to [slowShare] of what it was within this long. */
        val slowMs: Long = 4_000,
        val slowShare: Double = 0.5,
        /** Sliding to a halt takes no longer than this. */
        val slideMs: Long = 8_000,
        /** Standing still: this long, this slow on average, and never faster than [stirMps]. */
        val stillS: Double = 5.0,
        val stillMps: Double = 1.0,
        val stirMps: Double = 2.0,
        /** Without a GPS fix for longer than this, nobody knows. */
        val gapMs: Long = 3_000,
    )

    fun detect(motion: List<MotionSample>, track: List<TrackPoint>, runs: List<Leg>, cfg: Config = Config()): List<Wipeout> {
        if (motion.isEmpty() || track.size < 3) return emptyList()
        val tt = LongArray(track.size) { track[it].tMs }
        fun from(t: Long): Int {
            var lo = 0; var hi = tt.size
            while (lo < hi) { val m = (lo + hi) ushr 1; if (tt[m] < t) lo = m + 1 else hi = m }
            return lo
        }
        /** Track points from [a] to [b], both included. */
        fun between(a: Long, b: Long) = from(a) until from(b + 1)

        val need = need(motion, track, runs, cfg)
        val out = ArrayList<Wipeout>()
        var until = Long.MIN_VALUE
        for ((i, m) in motion.withIndex()) {
            // What follows a fall (rolling, getting up, clipping in) is part of it.
            if (jolt(m) < need || m.tMs < until) continue
            val speed = between(m.tMs - cfg.slackMs, m.tMs + cfg.slackMs).maxOfOrNull { track[it].speedMps } ?: continue
            if (speed < cfg.minSpeedMps) continue
            if (between(m.tMs, m.tMs + cfg.slowMs).none { track[it].speedMps <= speed * cfg.slowShare }) continue
            val rest = between(m.tMs, m.tMs + cfg.slideMs).firstOrNull { still(track, it, cfg) } ?: continue
            var end = rest
            while (end + 1 < tt.size && tt[end + 1] - tt[end] <= cfg.gapMs && track[end + 1].speedMps < cfg.stirMps) end++
            var g = m.peakG
            var k = i
            while (k < motion.size && motion[k].tMs <= tt[rest]) g = maxOf(g, motion[k++].peakG)
            out += Wipeout(m.tMs, speed, g, (tt[end] - tt[rest]) / 1000.0)
            until = tt[end]
        }
        return out
    }

    private fun jolt(m: MotionSample) = m.peakG - m.loadG

    /** How hard a jolt has to be on this day. */
    internal fun need(motion: List<MotionSample>, track: List<TrackPoint>, runs: List<Leg>, cfg: Config = Config()): Double {
        val perSecond = ArrayList<Double>()
        var sec = Long.MIN_VALUE
        var p = 0
        var r = 0
        for (m in motion) {
            while (r < runs.size && runs[r].endMs < m.tMs) r++
            if (r == runs.size) break
            if (m.tMs < runs[r].startMs) continue
            while (p + 1 < track.size && track[p + 1].tMs <= m.tMs) p++
            if (track[p].speedMps < cfg.minSpeedMps) continue
            if (m.tMs / 1000 != sec) { sec = m.tMs / 1000; perSecond += jolt(m) }
            else perSecond[perSecond.size - 1] = maxOf(perSecond.last(), jolt(m))
        }
        if (perSecond.size < cfg.minBumpS) return cfg.minJoltG
        perSecond.sort()
        val bump = perSecond[((perSecond.size - 1) * cfg.bumpShare).toInt()]
        return (bump * cfg.standOut).coerceIn(cfg.minJoltG, cfg.maxNeedG)
    }

    /** No movement from point [i] on, for as long as it takes to count. */
    private fun still(track: List<TrackPoint>, i: Int, cfg: Config): Boolean {
        var sum = 0.0
        var k = i
        while (true) {
            val v = track[k].speedMps
            if (v >= cfg.stirMps) return false
            sum += v
            if (track[k].tMs - track[i].tMs >= cfg.stillS * 1000) return sum / (k - i + 1) < cfg.stillMps
            if (k + 1 == track.size || track[k + 1].tMs - track[k].tMs > cfg.gapMs) return false
            k++
        }
    }
}
