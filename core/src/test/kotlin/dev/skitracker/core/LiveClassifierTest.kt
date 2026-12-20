package dev.skitracker.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LiveClassifierTest {

    private fun runDay(day: SyntheticDay): List<CueEvent> {
        val lc = LiveClassifier()
        val out = ArrayList<CueEvent>()
        var a = 0
        for (i in day.gps.indices) {
            lc.onPressure(day.baro[i].tMs, day.baro[i].hPa)
            while (a < day.accel.size && day.accel[a][0] < day.gps[i].tMs) {
                val s = day.accel[a++]
                lc.onAccel(s[0].toLong(), s[1], s[2], s[3])
            }
            out += lc.onGps(day.gps[i])
        }
        return out
    }

    @Test
    fun skiDayCueSequence() {
        val cues = runDay(SyntheticDay()).map { it.cue }
        val lap = listOf(Cue.LIFT_LINE, Cue.LIFT_ON, Cue.LIFT_OFF, Cue.LIFT_LINE, Cue.SKI_START, Cue.SKI_END)
        // Recording ends mid-run, so the last SKI_END never comes.
        assertEquals((List(5) { lap }.flatten()).dropLast(1), cues)
    }

    @Test
    fun cueTimingIsReasonable() {
        val day = SyntheticDay(laps = 1)
        val ev = runDay(day)
        val t0 = day.gps.first().tMs
        fun at(c: Cue) = (ev.first { it.cue == c }.tMs - t0) / 1000.0
        // Queue 0–180 s, lift 180–680 s, stand 680–800 s, run 800–1040 s.
        assertTrue(at(Cue.LIFT_LINE) in 30.0..45.0, "line at ${at(Cue.LIFT_LINE)}")
        assertTrue(at(Cue.LIFT_ON) in 180.0..205.0, "lift on at ${at(Cue.LIFT_ON)}")
        assertTrue(at(Cue.LIFT_OFF) in 680.0..705.0, "lift off at ${at(Cue.LIFT_OFF)}")
        assertTrue(at(Cue.SKI_START) in 800.0..808.0, "ski start at ${at(Cue.SKI_START)}")
    }

    @Test
    fun gpsOnlyStillDetectsLiftsAndRuns() {
        val day = SyntheticDay(laps = 2, gpsAltNoiseM = 4.0)
        val lc = LiveClassifier()
        val cues = ArrayList<Cue>()
        for (f in day.gps) cues += lc.onGps(f).map { it.cue }
        assertEquals(2, cues.count { it == Cue.LIFT_ON })
        assertEquals(2, cues.count { it == Cue.SKI_START })
    }

    // ---- walking / break -----------------------------------------------------------------

    private class Sim {
        val lc = LiveClassifier()
        val out = ArrayList<CueEvent>()
        var t = 1_766_000_000_000L
        var alt = 2800.0
        private val rnd = Random(7)

        /** [stepHz] > 0 adds boot footfalls (2.2 g spikes) at that cadence. */
        fun phase(seconds: Int, speed: Double, climb: Double = 0.0, stepHz: Double = 0.0, noiseG: Double = 0.04) {
            var nextStep = t
            repeat(seconds) {
                alt += climb
                lc.onPressure(t, Geo.altToPressureHPa(alt))
                for (j in 0 until 50) {
                    val ts = t + j * 20L
                    var g = 1.0 + noiseG * (rnd.nextDouble() * 2 - 1)
                    if (stepHz > 0 && ts >= nextStep) { g = 2.2; nextStep += (1000 / stepHz).toLong() }
                    lc.onAccel(ts, 0.0, 0.0, g * AirtimeDetector.G)
                }
                out += lc.onGps(GpsFix(t, 39.6, -106.0, alt, speed, 5.0))
                t += 1000
            }
        }
        val cues get() = out.map { it.cue }
    }

    @Test
    fun walkThenLongStopThenWalkIsABreak() {
        val s = Sim()
        s.phase(90, 1.2, stepHz = 1.6) // walk to the lodge
        s.phase(300, 0.0) // sit
        s.phase(60, 1.2, stepHz = 1.6) // walk out
        assertEquals(listOf(Cue.WALKING, Cue.BREAK), s.cues)
    }

    @Test
    fun walkThenWaitThenLiftIsNotABreak() {
        val s = Sim()
        s.phase(90, 1.2, stepHz = 1.6) // walk to the lift
        s.phase(240, 0.0) // queue
        s.phase(300, 2.5, climb = 1.2) // ride
        assertEquals(listOf(Cue.WALKING, Cue.LIFT_ON), s.cues)
    }

    @Test
    fun shortStopsPlayNothing() {
        val s = Sim()
        s.phase(20, 0.0)
        s.phase(60, 12.0, climb = -2.0) // ski
        s.phase(15, 0.0) // brief stop (< line threshold)
        s.phase(60, 12.0, climb = -2.0)
        s.phase(20, 0.0)
        // Short stop ends the run and restarts it, but no line/break cue.
        assertTrue(Cue.LIFT_LINE !in s.cues && Cue.BREAK !in s.cues, "${s.cues}")
        assertEquals(2, s.cues.count { it == Cue.SKI_START })
    }

    @Test
    fun shortPauseInAWalkPlaysNothing() {
        val s = Sim()
        s.phase(60, 1.2, stepHz = 1.6)
        s.phase(40, 0.0)
        s.phase(30, 1.2, stepHz = 1.6)
        assertEquals(listOf(Cue.WALKING), s.cues)
    }

    @Test
    fun fiveHzGpsGivesSameCues() {
        val day = SyntheticDay(laps = 2)
        val lc = LiveClassifier()
        val cues = ArrayList<Cue>()
        var a = 0
        for (i in day.gps.indices) {
            lc.onPressure(day.baro[i].tMs, day.baro[i].hPa)
            for (k in 0 until 5) {
                val t = day.gps[i].tMs + k * 200L
                while (a < day.accel.size && day.accel[a][0] < t) {
                    val s = day.accel[a++]; lc.onAccel(s[0].toLong(), s[1], s[2], s[3])
                }
                cues += lc.onGps(day.gps[i].copy(tMs = t)).map { it.cue }
            }
        }
        val lap = listOf(Cue.LIFT_LINE, Cue.LIFT_ON, Cue.LIFT_OFF, Cue.LIFT_LINE, Cue.SKI_START, Cue.SKI_END)
        assertEquals((lap + lap).dropLast(1), cues)
    }
}
