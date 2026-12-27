package dev.skitracker.core

import kotlin.math.sqrt

/**
 * Streaming jump detector for raw accelerometer data (TYPE_ACCELEROMETER, gravity included, m/s²).
 *
 * In the air the phone is in freefall, so |a| drops toward 0 g. A jump is a low-g stretch of
 * [Config.minAirMs]..[Config.maxAirMs] followed by a landing impact of at least
 * [Config.minLandingG] within [Config.landingWindowMs]. The impact check rejects
 * things like the phone being tossed onto a seat.
 *
 * Rough snow also drops below the threshold many times a second, but springs back above
 * [Config.contactG] in between. In the air nothing pushes, so one such reading ends the stretch.
 *
 * This finds everything that was in the air, small hops too. What counts as a jump is up to
 * [SkiAnalyzer.Config.minAirS], so that can change without the raw data.
 */
class AirtimeDetector(private val cfg: Config = Config()) {

    data class Config(
        val freefallG: Double = 0.45,
        val minAirMs: Long = 200,
        val maxAirMs: Long = 3_000,
        /** Short spikes above the freefall threshold tolerated inside one jump. */
        val glitchToleranceMs: Long = 60,
        /** A push this strong means the skis are on the snow, however short it is. */
        val contactG: Double = 0.9,
        val landingWindowMs: Long = 400,
        val minLandingG: Double = 1.6,
    )

    private var lowStart = -1L
    private var lastLow = -1L
    private var highPeakSinceLow = 0.0

    private var pendingTakeoff = -1L
    private var pendingLand = -1L
    private var pendingPeak = 0.0

    /** Feed one sample; returns a jump once its landing window has passed. */
    fun onSample(tMs: Long, ax: Double, ay: Double, az: Double): Jump? {
        val g = sqrt(ax * ax + ay * ay + az * az) / G
        var out: Jump? = null

        if (pendingLand >= 0) {
            if (tMs <= pendingLand + cfg.landingWindowMs) {
                if (g > pendingPeak) pendingPeak = g
            } else {
                out = finishPending()
            }
        }

        if (g < cfg.freefallG) {
            if (lowStart < 0) lowStart = tMs
            lastLow = tMs
            highPeakSinceLow = 0.0
        } else if (lowStart >= 0) {
            if (g > highPeakSinceLow) highPeakSinceLow = g
            if (tMs - lastLow > cfg.glitchToleranceMs || g >= cfg.contactG) {
                val dur = lastLow - lowStart
                if (dur in cfg.minAirMs..cfg.maxAirMs && pendingLand < 0) {
                    pendingTakeoff = lowStart
                    pendingLand = lastLow
                    pendingPeak = highPeakSinceLow
                }
                lowStart = -1
            }
        }
        return out
    }

    /** Call when recording stops to emit a jump still waiting on its landing window. */
    fun flush(): Jump? = if (pendingLand >= 0) finishPending() else null

    private fun finishPending(): Jump? {
        val j = if (pendingPeak >= cfg.minLandingG) Jump(pendingTakeoff, pendingLand, pendingPeak) else null
        pendingLand = -1
        pendingTakeoff = -1
        pendingPeak = 0.0
        return j
    }

    companion object {
        const val G = 9.80665
    }
}
