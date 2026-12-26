package dev.skitracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ForgotStopTest {
    private val t0 = 1_766_757_600_000L
    private val map = DemoData.pistesJson().let { Overpass.parse(it) }.filter { it.kind == PisteKind.LIFT }.map { LiftPoint(it.lats[0], it.lons[0]) }

    /** The recorder in small: the live state, the watch, and what it asked when. */
    private inner class Rec(val lifts: List<LiftPoint>?) {
        val live = LiveClassifier().also { it.lifts = lifts }
        val watch = ForgotStop()
        val asked = ArrayList<Pair<Long, ForgotStop.Ask>>()
        var t = t0; var lat = 39.6; var lon = -105.94; var alt = 2850.0
        private fun after() { watch.ask?.let { a -> if (asked.lastOrNull()?.second != a) asked += t to a } }

        fun fix(f: GpsFix, altM: Double) {
            t = f.tMs; lat = f.lat; lon = f.lon; alt = altM
            live.onPressure(t, Geo.altToPressureHPa(altM)); live.onGps(f)
            watch.onGps(f, live.state, lifts)
            if (t / 1000 % 10 == 0L) watch.onTick(t, altM)
            after()
        }
        fun day(seed: Int) { val d = DemoData.generateDay(t0, seed); val b = d.baro.associateBy { it.tMs / 1000 }
            for (f in d.gps) fix(f, b[f.tMs / 1000]?.let { Geo.pressureToAltM(it.hPa) } ?: f.altM) }
        /** Straight west at [speed], climbing or dropping [climbMps]. */
        fun go(seconds: Int, speed: Double, climbMps: Double = 0.0) = repeat(seconds) {
            fix(GpsFix(t + 1000, lat, lon - speed / 111_320 / kotlin.math.cos(Math.toRadians(lat)), alt + climbMps, speed, 5.0), alt + climbMps)
        }
        /** Indoors: no GPS at all. */
        fun dark(seconds: Int) = repeat(seconds / 10) { t += 10_000; watch.onTick(t, alt); after() }
    }

    @Test fun neverAsksDuringSkiDays() {
        for (seed in 1..12) for (lifts in listOf(map, null)) {
            val r = Rec(lifts); r.day(seed)
            assertTrue(r.watch.skied, "seed $seed: lifts were ridden")
            assertTrue(r.asked.isEmpty(), "seed $seed map ${lifts != null}: asked ${r.asked.map { (it.first - t0) / 60_000 to it.second }}")
        }
    }

    @Test fun asksOnTheDriveHomeAndKnowsWhereTheDayEnded() {
        for (seed in 1..6) for (lifts in listOf(map, null)) {
            val r = Rec(lifts); r.day(seed)
            r.go(300, 1.0); val car = r.t
            r.go(25 * 60, 20.0, -0.5)
            val (at, a) = assertNotNull(r.asked.firstOrNull(), "seed $seed map ${lifts != null}")
            assertEquals(1, r.asked.size)
            assertEquals(ForgotStop.Why.DRIVING, a.why)
            assertTrue(at - car < 8 * 60_000, "asked ${(at - car) / 1000} s into the drive")
            assertTrue(a.sinceMs - car in -5_000..5_000, "seed $seed map ${lifts != null}: day ends ${(a.sinceMs - car) / 1000} s from getting in the car, asked at ${(at - car) / 1000}")
        }
    }

    @Test fun trafficLightsDontMoveTheEnd() {
        val r = Rec(map); r.day(2); r.go(120, 0.8); val car = r.t
        repeat(4) { r.go(150, 15.0); r.go(90, 0.0) }
        r.go(600, 20.0)
        assertTrue(r.asked.single().second.sinceMs - car in -5_000..5_000)
    }

    @Test fun theDriveThereIsNotAsked() {
        val r = Rec(map); r.lon += 0.4; r.go(1500, 22.0, 0.6)
        assertTrue(r.asked.isEmpty())
    }

    @Test fun aLongLunchAndAShuttleAreFine() {
        val r = Rec(map); r.day(3)
        r.dark(80 * 60); r.go(20, 3.0)
        r.go(240, 9.0) // a bus round the base, never far from a lift
        assertTrue(r.asked.isEmpty(), "${r.asked}")
    }

    @Test fun leftOnAtHomeAsksOnceAndAnotherLiftTakesItBack() {
        val r = Rec(map); r.day(4); val end = r.t
        r.dark(5 * 3600)
        val (at, a) = r.asked.single()
        assertEquals(ForgotStop.Why.STILL, a.why)
        assertTrue(at - end in 60 * 60_000L..100 * 60_000L, "after ${(at - end) / 60_000} min")
        r.go(200, 2.5, 1.0) // on a lift again
        assertNull(r.watch.ask)
        r.day(5)
        assertEquals(1, r.asked.size)
    }

    @Test fun keepGoingIsRespected() {
        val r = Rec(map); r.day(1); r.go(300, 1.0); r.go(600, 20.0)
        assertNotNull(r.watch.ask)
        r.watch.keepGoing(r.t)
        r.go(20 * 60, 20.0)
        assertNull(r.watch.ask)
        r.dark(3 * 3600)
        assertEquals(ForgotStop.Why.STILL, r.watch.ask?.why)
    }

    @Test fun gpsGaps() {
        val g = GpsGap(0); g.onFix(1_000, 3000.0)
        assertEquals(GpsGap.Level.NONE, g.check(100_000, 3000.0))
        assertEquals(GpsGap.Level.QUIET, g.check(3_600_000, 3005.0)) // lunch
        assertEquals(GpsGap.Level.LOUD, g.check(400_000, 3100.0)) // skiing on without GPS
        g.onFix(401_000, 3100.0)
        assertEquals(GpsGap.Level.NONE, g.check(402_000, 3100.0))
        val n = GpsGap(0)
        assertEquals(GpsGap.Level.QUIET, n.check(300_000, Double.NaN)); assertEquals(GpsGap.Level.LOUD, n.check(700_000, Double.NaN))
    }

    @Test fun newDays() {
        val z = java.time.ZoneId.of("America/Denver")
        fun at(d: Int, h: Int) = java.time.ZonedDateTime.of(2026, 12, d, h, 0, 0, 0, z).toInstant().toEpochMilli()
        assertFalse(Zones.isNewDay(at(26, 9), at(26, 23), z))
        assertFalse(Zones.isNewDay(at(26, 17), at(27, 1), z)) // night skiing
        assertTrue(Zones.isNewDay(at(26, 9), at(27, 4), z))
        assertFalse(Zones.isNewDay(at(27, 1), at(27, 9), z))
    }
}
