package dev.skitracker.core

import kotlin.math.sqrt

/** What the live detector thinks you're doing right now. */
enum class LiveState { UNKNOWN, STILL, LIFT_LINE, LIFT, SKIING, WALKING, BREAK }

data class CueEvent(val tMs: Long, val cue: Cue, val state: LiveState)

/**
 * Fast streaming state detector that drives the audio cues while recording. It trades a few
 * seconds of lag for stability; the after-the-fact [SkiAnalyzer] still makes the final stats.
 *
 * Signals (evaluated once per GPS fix, ~1 Hz):
 *  - climb rate: least-squares slope of barometric altitude (GPS altitude if no barometer)
 *  - speed: median of the last 3 GPS speeds
 *  - footfalls: accelerometer impact peaks above [Config.impactG] (boot strides)
 *
 * Motion states: LIFT (steady climb, few impacts), SKIING (fast and descending, or very fast),
 * WALKING (regular impacts, slow), STILL (slow, no impacts). Each must hold for a dwell time.
 *
 * Cues: start and end for SKIING and LIFT; start only for WALKING, LIFT_LINE and BREAK.
 * A lift that stops on the way is still the same ride. What gives the top away is gliding off on the
 * level, the ramp down, or steps; a stopped chair has none of them (tuned on a real day).
 *
 * A short stop plays nothing. Standing still past [Config.lineS] within [Config.liftNearM] of where
 * a lift is boarded becomes LIFT_LINE; anywhere else it stays STILL. Lifts come from the map
 * ([lifts]) and from the ones ridden since recording started, so it works without a map after the
 * first ride. The exception is a stop that follows sustained walking: then it's undecided until either a lift starts (it was a line,
 * only the lift cue plays) or walking resumes after [Config.breakMinS] (it was a BREAK).
 */
class LiveClassifier(private val cfg: Config = Config()) {

    data class Config(
        val liftEnterClimbMps: Double = 0.5,
        val liftEnterWindowS: Double = 20.0,
        val liftStayClimbMps: Double = 0.15,
        val liftStayWindowS: Double = 10.0,
        val liftMaxImpacts: Int = 3,
        /** Gliding this far within [glideS] of the climb ending means you're off the lift. */
        val glideM: Double = 14.0,
        val glideS: Double = 10.0,
        /** So does going down at this rate while hardly moving: the ramp at the top. */
        val rampMps: Double = -0.1,
        val rampMaxSpeedMps: Double = 1.5,
        /** A lift standing still this long with nothing else to go by: give up on it. */
        val stoppedLiftS: Double = 180.0,
        /** Climbing on from within this distance of there, and no lower, is still the same ride. */
        val sameRideM: Double = 60.0,
        val sameRideDropM: Double = 5.0,
        val skiMinSpeedMps: Double = 3.0,
        val skiDescendMps: Double = -0.3,
        val skiFastSpeedMps: Double = 6.0,
        val skiStopSpeedMps: Double = 1.5,
        val walkMaxSpeedMps: Double = 2.5,
        val walkMinImpacts: Int = 5,
        val impactWindowS: Double = 6.0,
        val impactG: Double = 1.35,
        val impactRefractoryMs: Long = 300,
        val stillMaxSpeedMps: Double = 1.0,
        val dwellSkiS: Int = 3,
        val dwellWalkS: Int = 5,
        val dwellStillS: Int = 8,
        val dwellOffS: Int = 3,
        val lineS: Double = 30.0,
        /** How far from the boarding point a queue can reach, with room for GPS error. */
        val liftNearM: Double = 100.0,
        /** A ride this long teaches where its lift is boarded. */
        val learnRideS: Double = 60.0,
        val sustainedWalkS: Double = 45.0,
        val breakMinS: Double = 180.0,
    )

    var state: LiveState = LiveState.UNKNOWN
        private set

    /** Boarding points from the map; null or empty if not known. Safe to set from another thread. */
    @Volatile var lifts: List<LiftPoint>? = null
    private val ridden = ArrayList<LiftPoint>()
    private var boarding: LiftPoint? = null
    /** The last two minutes of positions: a lift is recognised some time after boarding. */
    private val recent = ArrayDeque<GpsFix>()

    private fun nearLift(): Boolean {
        val p = recent.lastOrNull() ?: return false
        fun near(l: LiftPoint) = Geo.distanceM(p.lat, p.lon, l.lat, l.lon) <= cfg.liftNearM
        return ridden.any(::near) || lifts.orEmpty().any(::near)
    }

    // --- inputs ---------------------------------------------------------------------------
    private val altT = ArrayDeque<Long>()
    private val altV = ArrayDeque<Double>()
    private val gpsAltT = ArrayDeque<Long>()
    private val gpsAltV = ArrayDeque<Double>()
    private val speeds = ArrayDeque<Double>()
    private val impacts = ArrayDeque<Long>()
    private var lastPressureMs = Long.MIN_VALUE

    private var prevG = 1.0
    private var prevPrevG = 1.0
    private var lastImpactMs = Long.MIN_VALUE / 2

    fun onPressure(tMs: Long, hPa: Double) {
        push(altT, altV, tMs, Geo.pressureToAltM(hPa), cfg.liftEnterWindowS + 5)
        lastPressureMs = tMs
    }

    fun onAccel(tMs: Long, ax: Double, ay: Double, az: Double) {
        val g = sqrt(ax * ax + ay * ay + az * az) / AirtimeDetector.G
        // Local maximum above the threshold = one footfall/impact.
        if (prevG > cfg.impactG && prevG >= prevPrevG && prevG > g && tMs - lastImpactMs >= cfg.impactRefractoryMs) {
            impacts.addLast(tMs)
            lastImpactMs = tMs
        }
        prevPrevG = prevG
        prevG = g
        while (impacts.isNotEmpty() && impacts.first() < tMs - (cfg.impactWindowS * 1000).toLong()) impacts.removeFirst()
    }

    /** Feed a GPS fix; returns the cues to play (usually none). */
    fun onGps(fix: GpsFix): List<CueEvent> {
        val t = fix.tMs
        if (!fix.altM.isNaN()) push(gpsAltT, gpsAltV, t, fix.altM, 35.0)
        speeds.addLast(maxOf(0.0, fix.speedMps))
        while (speeds.size > 5) speeds.removeFirst()
        // Dwell counts are in seconds: evaluate at most once a second whatever the GPS rate.
        if (t - lastEvalMs < 950) return emptyList()
        lastEvalMs = t
        recent.addLast(fix)
        while (recent.first().tMs < t - RECENT_MS) recent.removeFirst()
        return evaluate(t)
    }

    private var lastEvalMs = Long.MIN_VALUE / 2

    private fun push(ts: ArrayDeque<Long>, vs: ArrayDeque<Double>, t: Long, v: Double, keepS: Double) {
        ts.addLast(t); vs.addLast(v)
        while (ts.isNotEmpty() && ts.first() < t - (keepS * 1000).toLong()) { ts.removeFirst(); vs.removeFirst() }
    }

    /** Least-squares climb rate (m/s) over the last [windowS]; NaN if too little data. */
    private fun climb(t: Long, windowS: Double): Double {
        val useBaro = lastPressureMs >= t - 10_000
        val ts = if (useBaro) altT else gpsAltT
        val vs = if (useBaro) altV else gpsAltV
        // GPS altitude is noisy: look over a longer window.
        val w = if (useBaro) windowS else windowS * 1.5
        val from = t - (w * 1000).toLong()
        var n = 0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
        for (i in ts.indices) {
            if (ts[i] < from) continue
            val x = (ts[i] - t) / 1000.0
            val y = vs[i]
            n++; sx += x; sy += y; sxx += x * x; sxy += x * y
        }
        if (n < 5) return Double.NaN
        val den = n * sxx - sx * sx
        if (den <= 0) return Double.NaN
        val span = (t - ts.first { it >= from }) / 1000.0
        if (span < w * 0.6) return Double.NaN
        return (n * sxy - sx * sy) / den
    }

    private fun speed(): Double = speeds.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }

    // --- state machine --------------------------------------------------------------------
    private var candidate: LiveState? = null
    private var candidateCount = 0
    private var stateStartMs = 0L
    private var lineCued = false
    private var stillAfterWalk = false
    private var lastWalkS = 0.0

    /** Riding, but not climbing: since when, where that was, how far you got in the first moments, and the ramp. */
    private var levelMs = Long.MIN_VALUE
    private var levelAt: GpsFix? = null
    private var glidedM = 0.0
    private var ramp = false
    private var climbing = 0

    private fun gotOff() = ramp || glidedM >= cfg.glideM

    /** Where a ride was given up on with no sign of getting off: the lift may go on yet. */
    private class RideEnd(val at: GpsFix, val altM: Double, val boarding: LiftPoint?)
    private var rideEnd: RideEnd? = null

    private fun altNow(): Double = altV.lastOrNull() ?: gpsAltV.lastOrNull() ?: Double.NaN

    private fun trackLevel(t: Long, climb: Double) {
        if (state != LiveState.LIFT || climb.isNaN()) { levelMs = Long.MIN_VALUE; return }
        if (climb >= cfg.liftStayClimbMps) {
            // One bump isn't climbing on.
            if (++climbing >= CLIMB_ON_S) levelMs = Long.MIN_VALUE
            return
        }
        climbing = 0
        val now = recent.last()
        if (levelMs == Long.MIN_VALUE) {
            levelMs = t
            // The climb rate looks back over its window, so the level began about that long ago.
            levelAt = recent.firstOrNull { it.tMs >= t - (cfg.liftStayWindowS * 1000).toLong() } ?: now
            glidedM = 0.0
            ramp = false
        }
        if (climb <= cfg.rampMps && speed() < cfg.rampMaxSpeedMps) ramp = true
        if (t - levelMs <= cfg.glideS * 1000) levelAt?.let { glidedM = maxOf(glidedM, Geo.distanceM(it.lat, it.lon, now.lat, now.lon)) }
    }

    private fun rawCandidate(t: Long): LiveState? {
        val v = speed()
        val climbIn = climb(t, cfg.liftEnterWindowS)
        val climbStay = climb(t, cfg.liftStayWindowS)
        val nImp = impacts.size
        trackLevel(t, climbStay)

        if (state == LiveState.LIFT && !climbStay.isNaN() && climbStay >= cfg.liftStayClimbMps) return LiveState.LIFT
        if (!climbIn.isNaN() && climbIn >= cfg.liftEnterClimbMps && nImp <= cfg.liftMaxImpacts) return LiveState.LIFT

        val descending = !climbStay.isNaN() && climbStay <= cfg.skiDescendMps
        val notClimbing = climbStay.isNaN() || climbStay < cfg.liftStayClimbMps * 2
        if ((v >= cfg.skiMinSpeedMps && descending) || (v >= cfg.skiFastSpeedMps && notClimbing)) return LiveState.SKIING
        // Keep skiing through slow bits until actually stopped.
        if (state == LiveState.SKIING && v >= cfg.skiStopSpeedMps && notClimbing) return LiveState.SKIING

        if (nImp >= cfg.walkMinImpacts && v < cfg.walkMaxSpeedMps) return LiveState.WALKING
        if (state == LiveState.LIFT && !climbStay.isNaN()) {
            if (ramp && v < cfg.rampMaxSpeedMps) return LiveState.STILL
            if (!gotOff() && t - levelMs < cfg.stoppedLiftS * 1000) return LiveState.LIFT
            if (v < cfg.stillMaxSpeedMps) return LiveState.STILL
        }
        if (v < cfg.stillMaxSpeedMps && nImp < 2) return LiveState.STILL
        return null // ambiguous: hold the current state
    }

    private fun dwell(s: LiveState): Int = when (s) {
        LiveState.SKIING -> cfg.dwellSkiS
        LiveState.WALKING -> cfg.dwellWalkS
        LiveState.STILL -> if (state == LiveState.LIFT) cfg.dwellOffS else cfg.dwellStillS
        else -> 1
    }

    /** Motion state STILL covers the cue-level LIFT_LINE and BREAK states. */
    private fun motion(s: LiveState) = if (s == LiveState.LIFT_LINE || s == LiveState.BREAK) LiveState.STILL else s

    private fun evaluate(t: Long): List<CueEvent> {
        val out = ArrayList<CueEvent>()
        val c = rawCandidate(t)
        if (c == null || c == motion(state)) {
            candidate = null; candidateCount = 0
        } else {
            if (c == candidate) candidateCount++ else { candidate = c; candidateCount = 1 }
            if (candidateCount >= dwell(c)) {
                // Backdate the switch to when the candidate first appeared.
                switchTo(c, t - (candidateCount - 1) * 1000L, t, out)
                candidate = null; candidateCount = 0
            }
        }
        if (state == LiveState.STILL && !lineCued && !stillAfterWalk && (t - stateStartMs) / 1000.0 >= cfg.lineS && nearLift()) {
            lineCued = true
            state = LiveState.LIFT_LINE
            out += CueEvent(t, Cue.LIFT_LINE, state)
        }
        return out
    }

    private fun switchTo(new: LiveState, sinceMs: Long, now: Long, out: MutableList<CueEvent>) {
        val old = state
        val oldDurS = (sinceMs - stateStartMs) / 1000.0
        when (old) {
            LiveState.SKIING -> out += CueEvent(now, Cue.SKI_END, new)
            LiveState.LIFT -> {
                out += CueEvent(now, Cue.LIFT_OFF, new)
                if (oldDurS >= cfg.learnRideS) boarding?.let { if (it !in ridden) ridden += it }
                rideEnd = if (new != LiveState.STILL || gotOff()) null else recent.lastOrNull()?.let { RideEnd(it, altNow(), boarding) }
            }
            LiveState.WALKING -> lastWalkS = oldDurS
            else -> Unit
        }
        val wasStill = motion(old) == LiveState.STILL
        when (new) {
            LiveState.SKIING -> { out += CueEvent(now, Cue.SKI_START, new); rideEnd = null }
            LiveState.LIFT -> {
                val same = rideEnd?.takeIf { sameRide(it) }
                if (same == null) out += CueEvent(now, Cue.LIFT_ON, new)
                boarding = if (same != null) same.boarding else boardedAt(now)
                rideEnd = null
            }
            LiveState.WALKING -> when {
                wasStill && stillAfterWalk && oldDurS >= cfg.breakMinS -> {
                    // Walk → long stop → walk: that stop was a break.
                    out += CueEvent(now, Cue.BREAK, LiveState.WALKING)
                }
                // Short pause in a walk: no cue.
                wasStill && stillAfterWalk -> Unit
                else -> out += CueEvent(now, Cue.WALKING, new)
            }
            LiveState.STILL -> {
                lineCued = false
                stillAfterWalk = old == LiveState.WALKING && oldDurS >= cfg.sustainedWalkS
            }
            else -> Unit
        }
        // A pause inside a walk continues the same walk.
        if (!(new == LiveState.WALKING && wasStill && stillAfterWalk && oldDurS < cfg.breakMinS)) stateStartMs = sinceMs
        else stateStartMs = sinceMs - (lastWalkS * 1000).toLong()
        state = new
    }

    /** Whether the climb that just began goes on from [end]: the lift was only standing still. */
    private fun sameRide(end: RideEnd): Boolean {
        val p = recent.last()
        return altNow() >= end.altM - cfg.sameRideDropM && Geo.distanceM(p.lat, p.lon, end.at.lat, end.at.lon) <= cfg.sameRideM
    }

    /** Where you last stood still before the lift took you, or a little back if you never did. */
    private fun boardedAt(now: Long): LiftPoint? {
        val stood = recent.lastOrNull { it.speedMps in 0.0..<cfg.stillMaxSpeedMps }
        return (stood ?: recent.firstOrNull { it.tMs >= now - BOARD_LAG_MS })?.let { LiftPoint(it.lat, it.lon) }
    }

    private companion object {
        const val RECENT_MS = 120_000L
        const val CLIMB_ON_S = 5
        /** About how long after boarding the climb gives a lift away. */
        const val BOARD_LAG_MS = 15_000L
    }
}
