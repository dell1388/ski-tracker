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
    /** The last half minute of positions: a lift is recognised some seconds after boarding. */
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
        while (recent.first().tMs < t - 30_000) recent.removeFirst()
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

    private fun rawCandidate(t: Long): LiveState? {
        val v = speed()
        val climbIn = climb(t, cfg.liftEnterWindowS)
        val climbStay = climb(t, cfg.liftStayWindowS)
        val nImp = impacts.size

        if (state == LiveState.LIFT && !climbStay.isNaN() && climbStay >= cfg.liftStayClimbMps) return LiveState.LIFT
        if (!climbIn.isNaN() && climbIn >= cfg.liftEnterClimbMps && nImp <= cfg.liftMaxImpacts) return LiveState.LIFT

        val descending = !climbStay.isNaN() && climbStay <= cfg.skiDescendMps
        val notClimbing = climbStay.isNaN() || climbStay < cfg.liftStayClimbMps * 2
        if ((v >= cfg.skiMinSpeedMps && descending) || (v >= cfg.skiFastSpeedMps && notClimbing)) return LiveState.SKIING
        // Keep skiing through slow bits until actually stopped.
        if (state == LiveState.SKIING && v >= cfg.skiStopSpeedMps && notClimbing) return LiveState.SKIING

        if (nImp >= cfg.walkMinImpacts && v < cfg.walkMaxSpeedMps) return LiveState.WALKING
        if (v < cfg.stillMaxSpeedMps && nImp < 2) return LiveState.STILL
        return null // ambiguous: hold the current state
    }

    private fun dwell(s: LiveState): Int = when (s) {
        LiveState.SKIING -> cfg.dwellSkiS
        LiveState.WALKING -> cfg.dwellWalkS
        LiveState.STILL -> cfg.dwellStillS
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
                if (oldDurS >= cfg.learnRideS) boarding?.let { ridden += it }
            }
            LiveState.WALKING -> lastWalkS = oldDurS
            else -> Unit
        }
        val wasStill = motion(old) == LiveState.STILL
        when (new) {
            LiveState.SKIING -> out += CueEvent(now, Cue.SKI_START, new)
            LiveState.LIFT -> {
                out += CueEvent(now, Cue.LIFT_ON, new)
                boarding = recent.firstOrNull { it.tMs >= now - BOARD_LAG_MS }?.let { LiftPoint(it.lat, it.lon) }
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

    private companion object {
        /** About how long after boarding the climb gives a lift away. */
        const val BOARD_LAG_MS = 15_000L
    }
}
