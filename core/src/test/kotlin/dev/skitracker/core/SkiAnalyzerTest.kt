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
