package dev.skitracker.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LiveClassifierTest {

    /** Where each lap's queue is: the simulated day moves on, so every lap has its own lift. */
    private fun queues(day: SyntheticDay, laps: Int): List<LiftPoint> {
        val lapS = 1040
        return (0 until laps).map { day.gps[it * lapS + 60].let { g -> LiftPoint(g.lat, g.lon) } }
    }

    private fun runDay(day: SyntheticDay, lifts: List<LiftPoint>? = null): List<CueEvent> {
        val lc = LiveClassifier()
        lc.lifts = lifts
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
        val day = SyntheticDay()
        val cues = runDay(day, queues(day, 5)).map { it.cue }
        val lap = listOf(Cue.LIFT_LINE, Cue.LIFT_ON, Cue.LIFT_OFF, Cue.SKI_START, Cue.SKI_END)
        // Recording ends mid-run, so the last SKI_END never comes.
        assertEquals((List(5) { lap }.flatten()).dropLast(1), cues)
    }

    @Test
    fun cueTimingIsReasonable() {
        val day = SyntheticDay(laps = 1)
        val ev = runDay(day, queues(day, 1))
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
        var lat = 39.6
        private val rnd = Random(7)

        /** [stepHz] > 0 adds boot footfalls (2.2 g spikes) at that cadence. */
        fun phase(seconds: Int, speed: Double, climb: Double = 0.0, stepHz: Double = 0.0, noiseG: Double = 0.04, north: Double = 0.0) {
            var nextStep = t
            repeat(seconds) {
                alt += climb
                lat += north / 111_320.0
                lc.onPressure(t, Geo.altToPressureHPa(alt))
                for (j in 0 until 50) {
                    val ts = t + j * 20L
                    var g = 1.0 + noiseG * (rnd.nextDouble() * 2 - 1)
                    if (stepHz > 0 && ts >= nextStep) { g = 2.2; nextStep += (1000 / stepHz).toLong() }
                    lc.onAccel(ts, 0.0, 0.0, g * AirtimeDetector.G)
                }
                out += lc.onGps(GpsFix(t, lat, -106.0, alt, speed, 5.0))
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
        lc.lifts = queues(day, 2)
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
        val lap = listOf(Cue.LIFT_LINE, Cue.LIFT_ON, Cue.LIFT_OFF, Cue.SKI_START, Cue.SKI_END)
        assertEquals((lap + lap).dropLast(1), cues)
    }

    // ---- lifts that stop on the way ---------------------------------------------------------

    @Test
    fun aStoppedLiftIsStillTheSameRide() {
        val s = Sim()
        s.phase(60, 0.0)
        s.phase(120, 2.5, climb = 1.2, north = 2.5)
        s.phase(90, 0.0) // the lift stands still
        assertEquals(LiveState.LIFT, s.lc.state)
        s.phase(120, 2.5, climb = 1.2, north = 2.5)
        s.phase(10, 2.5, north = 2.5) // off
        s.phase(60, 0.0)
        assertEquals(listOf(Cue.LIFT_ON, Cue.LIFT_OFF), s.cues)
    }

    @Test
    fun aLiftStoppedForAgesGoesOnWithoutAnotherCue() {
        val s = Sim()
        s.phase(120, 2.5, climb = 1.2, north = 2.5)
        s.phase(400, 0.0)
        s.phase(120, 2.5, climb = 1.2, north = 2.5)
        s.phase(10, 2.5, north = 2.5)
        s.phase(60, 0.0)
        assertEquals(1, s.cues.count { it == Cue.LIFT_ON })
        assertTrue(Cue.LIFT_LINE !in s.cues, "a stop halfway up is no line: ${s.cues}")
    }

    @Test
    fun theNextLiftUpIsAnotherRide() {
        val s = Sim()
        repeat(2) {
            s.phase(180, 2.5, climb = 1.2, north = 2.5)
            s.phase(10, 2.5, north = 2.5)
            s.phase(30, 2.0, climb = -0.3, north = 3.0) // over to the next one
            s.phase(60, 0.0)
        }
        assertEquals(2, s.cues.count { it == Cue.LIFT_ON })
    }

    @Test
    fun gettingOffIsNoticedSoon() {
        for (ramp in listOf(false, true)) {
            val s = Sim()
            s.phase(180, 2.5, climb = 1.2, north = 2.5)
            val top = s.t
            if (ramp) s.phase(4, 1.0, climb = -0.5, north = 1.0) else s.phase(8, 2.5, north = 2.5)
            s.phase(60, 0.0)
            val off = s.out.single { it.cue == Cue.LIFT_OFF }
            assertTrue((off.tMs - top) / 1000 in 0..25, "off after ${(off.tMs - top) / 1000} s, ramp $ramp")
        }
    }

    // ---- lift line only near a lift --------------------------------------------------------

    @Test
    fun longStopAwayFromLiftsIsJustStopped() {
        val s = Sim()
        s.lc.lifts = listOf(LiftPoint(39.6, -106.0))
        s.phase(60, 12.0, climb = -2.0, north = -10.0) // ends 600 m from the lift
        s.phase(300, 0.0)
        assertEquals(LiveState.STILL, s.lc.state)
        assertTrue(Cue.LIFT_LINE !in s.cues)
    }

    @Test
    fun longStopAtALiftIsALine() {
        val s = Sim()
        s.lc.lifts = listOf(LiftPoint(39.6 - 660 / 111_320.0, -106.0))
        s.phase(60, 12.0, climb = -2.0, north = -10.0) // ends 60 m from it
        s.phase(60, 0.0)
        assertEquals(LiveState.LIFT_LINE, s.lc.state)
    }

    @Test
    fun shufflingUpToTheLiftTurnsTheStopIntoALine() {
        val s = Sim()
        s.lc.lifts = listOf(LiftPoint(39.6, -106.0))
        s.lat = 39.6 - 160 / 111_320.0
        s.phase(60, 0.0)
        assertEquals(LiveState.STILL, s.lc.state)
        s.phase(200, 0.4, north = 0.4)
        assertEquals(LiveState.LIFT_LINE, s.lc.state)
    }

    @Test
    fun withoutAMapItLearnsLiftsFromRides() {
        val s = Sim()
        s.phase(120, 0.0)
        assertEquals(LiveState.STILL, s.lc.state) // unknown lift, no map
        s.phase(300, 2.5, climb = 1.2, north = 2.5) // ride 750 m
        s.phase(10, 2.5, north = 2.5) // glide off
        s.phase(90, 0.0)
        assertEquals(LiveState.STILL, s.lc.state) // the top is not a line
        s.phase(75, 10.0, climb = -4.8, north = -10.0) // back down
        s.phase(60, 0.0)
        assertEquals(LiveState.LIFT_LINE, s.lc.state)
        assertEquals(1, s.cues.count { it == Cue.LIFT_LINE })
    }

    @Test
    fun keystoneLiftsKeepTheirBottomEndThroughSaving() {
        val json = javaClass.getResource("/demo/keystone.json")!!.readText()
        val c = LiftArea.center(39.5979, -105.9412)
        assertEquals(LiftPoint(39.6, -105.9), c)
        val a = LiftArea.fromOverpass(c, json)
        assertEquals(19, a.points.size)
        assertEquals(a, LiftArea.parse(a.format()))
        fun near(la: Double, lo: Double) = a.points.any { Geo.distanceM(it.lat, it.lon, la, lo) < 100 }
        assertTrue(near(39.603916, -105.953871), "Peru Express, bottom")
        assertTrue(!near(39.587303, -105.957103) && !near(39.563369, -105.914655), "tops")
        assertTrue(a.covers(39.56, -105.93) && !a.covers(39.2, -106.8))
    }

    @Test
    fun aServerErrorIsNotAnEmptyMap() {
        val c = LiftPoint(39.6, -105.9)
        for (bad in listOf("<html>busy</html>", "{}", """{"elements":[],"remark":"runtime error: Query timed out"}""")) {
            assertTrue(runCatching { LiftArea.fromOverpass(c, bad) }.isFailure, bad)
        }
        assertEquals(0, LiftArea.fromOverpass(c, """{"elements":[]}""").points.size)
    }
}
