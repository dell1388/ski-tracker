package dev.skitracker.core

import kotlin.math.abs

/**
 * Notices a recording that someone probably forgot to stop: they are driving away from the lifts, or
 * nothing has moved for a long time. It only says so ([ask]); a wrong guess must never end or cut a
 * day, since long lunches, slow lifts and shuttle rides are ordinary. The answer is up to the skier.
 *
 * Asks only once a lift was ridden, so the drive to the hill doesn't count. An ask goes away by itself
 * when another lift is ridden.
 */
class ForgotStop(private val cfg: Config = Config()) {

    enum class Why { DRIVING, STILL }

    /** [sinceMs]: when the skiing seems to have ended, so the day can be ended there. */
    data class Ask(val why: Why, val sinceMs: Long)

    data class Config(
        /** This far from every known lift is off the mountain. */
        val awayM: Double = 3_000.0,
        /** Cars are parked no further than this from one. */
        val parkM: Double = 1_000.0,
        /** With lifts known: this much ground, as the crow flies, over [driveMs]. No run away from all lifts does that. */
        val driveM: Double = 1_500.0,
        val driveMs: Long = 3 * 60_000,
        /** Without a lift map: more ground than any run covers in the time. */
        val blindM: Double = 6_000.0,
        val blindMs: Long = 6 * 60_000,
        val stillMs: Long = 90 * 60_000,
        val stillM: Double = 200.0,
        /** Up or down this much in [altMs] is moving, even without GPS. */
        val stillAltM: Double = 20.0,
        val altMs: Long = 10 * 60_000,
        /** Standing or walking this long comes before getting into a car. */
        val pauseMs: Long = 60_000,
        val slowMps: Double = 2.5,
        /** Lifts don't go faster; a car climbing a hill does. */
        val maxLiftMps: Double = 9.0,
        val rideMs: Long = 60_000,
        val snoozeMs: Long = 60 * 60_000,
        val maxAccuracyM: Double = 60.0,
    )

    var ask: Ask? = null
        private set
    /** A lift was ridden, in this recording or in an earlier one of the day. */
    var skied = false

    private class At(val t: Long, val lat: Double, val lon: Double)

    /** Where it was, about every 10 s for as long as the longest question needs. */
    private val path = ArrayDeque<At>()
    private var anchor: At? = null
    private var alts = ArrayDeque<Pair<Long, Double>>()
    private var quietUntil = Long.MIN_VALUE
    private var slowSince = -1L
    private var slowLast = -1L
    /** Ends of stretches of standing or walking, and whether there was a lift nearby. */
    private val pauses = ArrayDeque<Pair<Long, Boolean>>()
    private var lastNear = -1L
    private var rideSince = -1L

    fun onGps(f: GpsFix, state: LiveState, lifts: List<LiftPoint>?) {
        if (f.accuracyM > cfg.maxAccuracyM) return
        val t = f.tMs
        val known = !lifts.isNullOrEmpty()
        val liftM = if (known) lifts!!.minOf { Geo.distanceM(f.lat, f.lon, it.lat, it.lon) } else 0.0
        val near = liftM <= cfg.awayM
        if (near) lastNear = t

        val a = anchor
        if (a == null || Geo.distanceM(a.lat, a.lon, f.lat, f.lon) > cfg.stillM) anchor = At(t, f.lat, f.lon)

        if (f.speedMps < cfg.slowMps) { if (slowSince < 0) slowSince = t; slowLast = t }
        else {
            if (slowSince >= 0 && t - slowSince >= cfg.pauseMs) { pauses.addLast(slowLast to (liftM <= cfg.parkM)); while (pauses.size > 60) pauses.removeFirst() }
            slowSince = -1
        }

        if (state == LiveState.LIFT && near && f.speedMps < cfg.maxLiftMps) {
            if (rideSince < 0) rideSince = t
            if (t - rideSince >= cfg.rideMs) { skied = true; ask = null; quietUntil = minOf(quietUntil, t) }
        } else rideSince = -1

        if (path.isEmpty() || t - path.last().t >= 10_000) {
            path.addLast(At(t, f.lat, f.lon))
            while (path.first().t < t - maxOf(cfg.blindMs, cfg.driveMs) - 30_000) path.removeFirst()
            if (skied && ask == null && t >= quietUntil) drive(t, f, known, near)?.let { ask = it }
        }
    }

    private fun drive(t: Long, f: GpsFix, known: Boolean, near: Boolean): Ask? {
        if (known && near) return null
        val overMs = if (known) cfg.driveMs else cfg.blindMs
        val from = path.lastOrNull { it.t <= t - overMs } ?: return null
        if (t - from.t > overMs + 60_000) return null // a hole in the GPS, not a drive
        if (Geo.distanceM(from.lat, from.lon, f.lat, f.lon) < if (known) cfg.driveM else cfg.blindM) return null
        // They got into the car after the last pause near the lifts; stops further on are traffic.
        val left = if (known) pauses.lastOrNull { it.second }?.first ?: lastNear else pauses.lastOrNull { it.first <= from.t + overMs / 2 }?.first ?: from.t
        return Ask(Why.DRIVING, if (left > 0) left else from.t)
    }

    /** Call every few seconds: works without GPS too, as in a house. [altM] is the barometer's, NaN without one. */
    fun onTick(tMs: Long, altM: Double = Double.NaN) {
        if (!altM.isNaN()) {
            if (alts.isEmpty() || tMs - alts.last().first >= 60_000) alts.addLast(tMs to altM)
            while (alts.first().first < tMs - cfg.altMs) alts.removeFirst()
            if (abs(altM - alts.first().second) > cfg.stillAltM) { anchor = anchor?.let { At(tMs, it.lat, it.lon) }; alts.clear() }
        }
        val a = anchor ?: return
        if (skied && ask == null && tMs >= quietUntil && tMs - a.t >= cfg.stillMs) ask = Ask(Why.STILL, a.t)
    }

    /** They said they're still skiing. */
    fun keepGoing(tMs: Long) {
        ask = null
        quietUntil = tMs + cfg.snoozeMs
        anchor = anchor?.let { At(tMs, it.lat, it.lon) }
        path.clear()
    }
}

/** Notices when GPS points stop coming while Location is on. */
class GpsGap(startMs: Long) {
    enum class Level { NONE, /** Say so on screen: probably indoors. */ QUIET, /** Say so out loud: ground is being covered. */ LOUD }

    private var lastMs = startMs
    private var lastAltM = Double.NaN

    fun sinceMs(): Long = lastMs

    fun onFix(tMs: Long, altM: Double) { lastMs = tMs; lastAltM = altM }

    fun check(tMs: Long, altM: Double): Level {
        if (lastAltM.isNaN()) lastAltM = altM
        val gap = tMs - lastMs
        return when {
            gap < QUIET_MS -> Level.NONE
            altM.isNaN() || lastAltM.isNaN() -> if (gap >= 10 * 60_000) Level.LOUD else Level.QUIET
            // Lunch in the lodge has no GPS either; going up or down without it is a hole in the day.
            gap >= 5 * 60_000 && abs(altM - lastAltM) >= 40 -> Level.LOUD
            else -> Level.QUIET
        }
    }

    companion object { const val QUIET_MS = 3 * 60_000L }
}
