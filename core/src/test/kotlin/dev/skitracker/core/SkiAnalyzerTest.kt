package dev.skitracker.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SkiAnalyzerTest {

    private fun near(expected: Double, actual: Double, tol: Double, what: String) =
        assertTrue(abs(expected - actual) <= tol, "$what: expected $expected ± $tol, got $actual")

    @Test
    fun fullDayWithBarometer() {
        val day = SyntheticDay()
        val jumps = day.detectJumps()
        val s = SkiAnalyzer.analyze(day.gps, day.baro, jumps)

        assertEquals(AltitudeSource.BAROMETER, s.altitudeSource)
        assertEquals(5, s.runCount, "runs")
        assertEquals(5, s.liftCount, "lifts")
        near(3000.0, s.totalVerticalM, 150.0, "total vertical")
        near(3000.0, s.liftVerticalM, 150.0, "lift vertical")
        near(day.expectedTopSpeed, s.topSpeedMps, 1.5, "top speed (80 m/s glitch must be filtered)")
        near(2800.0, s.minAltM, 15.0, "min alt")
        near(3400.0, s.maxAltM, 15.0, "max alt")
        for (r in s.runs) near(600.0, r.verticalM, 40.0, "run vertical")
        for (r in s.runs) near(240.0, r.durationS, 15.0, "run duration (trimmed)")
        for (l in s.lifts) near(500.0, l.durationS, 30.0, "lift duration (queue trimmed)")
        assertEquals(4, s.jumpCount, "jumps (blip must not count)")
        near(0.9, s.longestAirS, 0.06, "longest airtime")
        assertTrue(s.maxLandingG >= 2.5, "landing g")
        assertEquals(listOf(0, 3, 0, 1, 0), s.runs.map { it.jumps.size }, "jumps per run")
        assertTrue(s.runDistanceM > 5 * 3000, "run distance ${s.runDistanceM}")
    }

    @Test
    fun gpsOnlyStillFindsRuns() {
        val day = SyntheticDay(gpsAltNoiseM = 8.0)
        val s = SkiAnalyzer.analyze(day.gps)
        assertEquals(AltitudeSource.GPS, s.altitudeSource)
        assertEquals(5, s.runCount)
        assertEquals(5, s.liftCount)
        near(3000.0, s.totalVerticalM, 200.0, "total vertical")
    }

    @Test
    fun noisyGpsAloneDoesNotSplitRuns() {
        // Big GPS altitude noise, barometer fixes the shape.
        val day = SyntheticDay(gpsAltNoiseM = 20.0)
        val s = SkiAnalyzer.analyze(day.gps, day.baro, emptyList())
        assertEquals(5, s.runCount)
        near(3000.0, s.totalVerticalM, 150.0, "total vertical")
    }

    @Test
    fun slowClimbIsNotALift() {
        val t0 = 0L
        val gps = (0..800).map { i ->
            GpsFix(t0 + i * 1000L, 46.0 + i * 1e-5, 7.0, 1500.0 + i * 0.15, 0.6, 5.0)
        }
        val s = SkiAnalyzer.analyze(gps)
        assertEquals(0, s.liftCount)
        assertEquals(1, s.legs.count { it.type == LegType.CLIMB })
    }

    /** Altitude over time from (seconds, metres per second) steps, with barometer noise. */
    /** A quarter second over a bump is stored but isn't a jump, on days recorded earlier too. */
    @Test
    fun smallHopsAreNotJumps() {
        val d = DemoData.season(1, 1_766_000_000_000L, seed = 3).first()
        val run = SkiAnalyzer.analyze(d.gps, d.baro).runs.first { it.durationS > 60 }
        val t = run.startMs + 20_000
        fun jumps(vararg ms: Long) = ms.mapIndexed { i, x -> Jump(t + i * 5000, t + i * 5000 + x, 5.0) }
        val s = SkiAnalyzer.analyze(d.gps, d.baro, jumps(220, 299, 300, 500), d.motion)
        assertEquals(listOf(0.3, 0.5), s.jumps.map { it.airtimeS })
        assertEquals(2, s.airs.size)
    }

    private fun climbDay(vararg steps: Pair<Int, Double>, seed: Int = 1, baroOn: Boolean = true): SessionSummary {
        val rnd = java.util.Random(seed.toLong())
        val gps = ArrayList<GpsFix>(); val baro = ArrayList<PressureSample>()
        var alt = 2800.0; var lat = 39.6; var t = 1_766_000_000_000L
        for ((sec, up) in steps) repeat(sec) {
            alt += up
            val v = when { up > 0.25 -> 4.5; up > 0.0 -> 0.7; up < 0.0 -> 10.0; else -> 0.0 }
            lat += v / 111_320.0
            gps += GpsFix(t, lat, -106.0, alt + 5 * rnd.nextGaussian(), v, 5.0, 8.0)
            if (baroOn) baro += PressureSample(t, Geo.altToPressureHPa(alt) + 0.03 * rnd.nextGaussian())
            t += 1000
        }
        return SkiAnalyzer.analyze(gps, baro)
    }

    @Test
    fun longLineAboveTheLowestPointIsNotPartOfTheRide() {
        // Down a run, a short walk up to the lift, 20 minutes in line, then an 8 minute ride.
        for (seed in 1..10) for (walkUp in listOf(0.05, 0.1, 0.2)) {
            val s = climbDay(120 to -2.5, 60 to walkUp, 1200 to 0.0, 480 to 1.0, 60 to 0.0, 120 to -2.5, seed = seed)
            assertEquals(listOf(LegType.RUN, LegType.LIFT, LegType.RUN), s.legs.map { it.type }, "seed $seed walk $walkUp")
            near(475.0, s.lifts[0].durationS, 25.0, "ride time")
            near(1260.0, s.lifts[0].waitS, 40.0, "line")
        }
    }

    @Test
    fun liftThatStopsHalfwayIsStillALift() {
        val s = climbDay(120 to -2.5, 100 to 0.0, 200 to 0.8, 900 to 0.0, 200 to 0.8, 60 to 0.0, 120 to -2.5)
        assertEquals(1, s.liftCount)
        assertEquals(0, s.legs.count { it.type == LegType.CLIMB })
    }

    @Test
    fun realHikesStayHikes() {
        for (seed in 1..10) for (rate in listOf(0.1, 0.15, 0.2)) for (baro in listOf(true, false)) {
            val s = climbDay(120 to -2.5, 60 to 0.0, 900 to rate, 300 to 0.0, 600 to rate, 60 to 0.0, 120 to -2.5, seed = seed, baroOn = baro)
            assertEquals(0, s.liftCount, "seed $seed rate $rate baro $baro")
            assertEquals(1, s.legs.count { it.type == LegType.CLIMB }, "seed $seed rate $rate baro $baro")
        }
    }

    @Test
    fun demoDaysHaveNoHikes() {
        // Demo skiers only ride lifts. Seeds 14, 25, 33 and 60 used to show one as a hike.
        val last = 1_797_861_600_000L // Dec 21, 2026, 9:00 AM Eastern
        for (seed in listOf(14, 25, 33, 60)) for (d in DemoData.season(5, last, seed = seed)) {
            val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps)
            assertEquals(0, s.legs.count { it.type == LegType.CLIMB }, "seed $seed")
        }
    }

    @Test
    fun standingStillHasNoLegs() {
        val gps = (0..600).map { GpsFix(it * 1000L, 46.0, 7.0, 1500.0 + (it % 7) - 3, 0.2, 5.0) }
        val s = SkiAnalyzer.analyze(gps)
        assertEquals(0, s.legs.size)
    }

    @Test
    fun csvRoundTrip() {
        val day = SyntheticDay(laps = 1)
        val gps = SessionCsv.parseGps((listOf(SessionCsv.GPS_HEADER) + day.gps.map(SessionCsv::gpsLine)).asSequence())
        val baro = SessionCsv.parseBaro((listOf(SessionCsv.BARO_HEADER) + day.baro.map(SessionCsv::baroLine) + "1766000").asSequence())
        assertEquals(day.gps.size, gps.size)
        assertEquals(day.baro.size, baro.size, "truncated last line is skipped")
        val s = SkiAnalyzer.analyze(gps, baro)
        assertEquals(1, s.runCount)
        assertTrue(Gpx.write(s).contains("<trkpt"))
    }

    @Test
    fun pressureAltitudeRoundTrip() {
        for (h in listOf(0.0, 1000.0, 3500.0)) near(h, Geo.pressureToAltM(Geo.altToPressureHPa(h)), 0.01, "alt")
    }

    /** The same day at 5 Hz GPS (independent altitude noise per fix). */
    private fun at5Hz(day: SyntheticDay): List<GpsFix> {
        val rnd = kotlin.random.Random(9)
        fun g() = java.util.Random(rnd.nextLong()).nextGaussian()
        return day.gps.zipWithNext().flatMap { (a, b) ->
            (0 until 5).map { k ->
                val f = k / 5.0
                GpsFix(
                    a.tMs + k * 200L, a.lat + (b.lat - a.lat) * f, a.lon + (b.lon - a.lon) * f,
                    a.altM + (b.altM - a.altM) * f + 6.0 * g(), a.speedMps + (b.speedMps - a.speedMps) * f, 5.0, 8.0,
                )
            }
        }
    }

    @Test
    fun fiveHzGpsGivesSameResults() {
        val day = SyntheticDay()
        val gps = at5Hz(day)
        val withBaro = SkiAnalyzer.analyze(gps, day.baro)
        assertEquals(5, withBaro.runCount)
        near(3000.0, withBaro.totalVerticalM, 150.0, "vertical, 5 Hz + baro")
        val gpsOnly = SkiAnalyzer.analyze(gps)
        assertEquals(5, gpsOnly.runCount)
        assertEquals(5, gpsOnly.liftCount)
        near(3000.0, gpsOnly.totalVerticalM, 200.0, "vertical, 5 Hz GPS only")
    }
}
