package dev.skitracker.core

import java.util.Random
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FatigueTest {
    /**
     * A day of runs with ordinary run-to-run differences, losing [fade] of speed, force and
     * rhythm by the end. [easier]: slopes get gentler all day, which must not look like fading.
     */
    private fun day(rnd: Random, runs: Int, fade: Double, easier: Boolean = false): SessionSummary {
        val turns = ArrayList<Turn>(); val legs = ArrayList<Leg>()
        val t0 = 1_766_000_000_000L
        var t = t0
        for (r in 0 until runs) {
            val f = 1 - fade * r / (runs - 1.0)
            val pitch = if (easier) 18.0 - 10.0 * r / runs else 8 + 10 * rnd.nextDouble()
            val v = 11 * f * (1 + 0.07 * rnd.nextGaussian())
            val force = 0.6 * f * (1 + 0.1 * rnd.nextGaussian())
            val jitter = 0.1 + 0.5 * (1 - f) + 0.03 * abs(rnd.nextGaussian())
            val a = t
            repeat(20 + rnd.nextInt(60)) {
                val p = pitch + 3 * rnd.nextGaussian()
                val d = (1600 * (1 + jitter * rnd.nextGaussian())).toLong().coerceAtLeast(500)
                turns += Turn(t, t + d, it % 2 == 0, 80.0, 1 + (force + 0.03 * (p - 13)) * (1 + 0.15 * rnd.nextGaussian()),
                    v + 0.4 * (p - 13) + rnd.nextGaussian(), p)
                t += d
            }
            legs += Leg(LegType.RUN, a, t, 500.0, 0.0, 1000.0, 15.0, 100.0, emptyList())
            t += 900_000
        }
        return SessionSummary(t0, t, legs, emptyList(), AltitudeSource.GPS, turns, ForceTrace(longArrayOf(t0), floatArrayOf(1f), floatArrayOf(1f)))
    }

    private fun share(v: Fatigue.Verdict, runs: Int, fade: Double, easier: Boolean = false): Double {
        val rnd = Random(5)
        return (1..300).count { Fatigue.of(day(rnd, runs, fade, easier)).verdict == v } / 300.0
    }

    @Test
    fun steadyDaysReadSteady() {
        for (n in listOf(7, 12, 20)) {
            assertTrue(share(Fatigue.Verdict.STEADY, n, 0.0) > 0.95)
            assertTrue(share(Fatigue.Verdict.STEADY, n, 0.0, easier = true) > 0.95, "easier trails after lunch aren't fading")
        }
    }

    @Test
    fun realFadeShows() {
        assertTrue(share(Fatigue.Verdict.FADING, 12, 0.3) > 0.9)
        assertTrue(share(Fatigue.Verdict.FADING, 20, 0.2) > 0.9)
        assertTrue(share(Fatigue.Verdict.BUILDING, 12, 0.3) < 0.01)
    }

    @Test
    fun needsEnoughRuns() {
        assertEquals(Fatigue.Verdict.TOO_FEW, Fatigue.of(day(Random(1), 5, 0.3)).verdict)
    }

    @Test
    fun demoDaysShowBothKinds() {
        val v = DemoData.season(5, 1_766_000_000_000L).map { d ->
            val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps, d.motion)
            assertTrue(s.turns.size > 200, "${s.turns.size} turns")
            val st = TurnStats.ofDay(s)
            assertTrue(st.avgTurnG in 1.05..2.2, "avg ${st.avgTurnG}")
            assertTrue(st.strongestG < 3.5, "top ${st.strongestG}")
            assertTrue(st.left.size.toDouble() / st.count in 0.4..0.6)
            Fatigue.of(s).verdict
        }
        println("demo verdicts $v")
        assertTrue(Fatigue.Verdict.FADING in v && Fatigue.Verdict.STEADY in v, "$v")
    }
}
