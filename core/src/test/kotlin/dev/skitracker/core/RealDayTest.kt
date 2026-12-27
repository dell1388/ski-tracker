package dev.skitracker.core

import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Made-up scenes of the things a first real ski day got wrong. */
class RealDayTest {

    /** A phone in a pocket: positions and pressure once a second, knocks five times. */
    private class Scene {
        val gps = ArrayList<GpsFix>()
        val baro = ArrayList<PressureSample>()
        val motion = ArrayList<MotionSample>()
        var t = 1_766_000_000_000L
        private var alt = 1000.0
        private var lat = 45.0
        private var lon = 10.0

        /** [turn] = degrees of heading change a second; [steps] = on foot. */
        fun go(seconds: Int, speed: Double, climb: Double = 0.0, heading: Double = 0.0, turn: Double = 0.0, steps: Boolean = false): Scene {
            var h = heading
            repeat(seconds) {
                alt += climb
                lat += speed * cos(Math.toRadians(h)) / 111_320.0
                lon += speed * sin(Math.toRadians(h)) / (111_320.0 * cos(Math.toRadians(lat)))
                h += turn
                gps += GpsFix(t, lat, lon, alt, speed, 5.0)
                baro += PressureSample(t, Geo.altToPressureHPa(alt))
                for (k in 0 until 5) motion += MotionSample(t + k * 200, 0.0, 1.0, if (steps && k % 2 == 0) 1.8 else 1.05)
                t += 1000
            }
            return this
        }
        fun stand(seconds: Int) = go(seconds, 0.0)
        fun ride(seconds: Int = 400) = go(20, 2.0).go(seconds, 2.0, 0.5).go(12, 2.0)
        fun ski(seconds: Int = 150) = go(seconds, 9.0, -200.0 / seconds, heading = 180.0)
        fun legs() = SkiAnalyzer.analyze(gps, baro, motion = motion).legs
        fun types() = legs().map { it.type }
    }

    private val R = LegType.RUN
    private val L = LegType.LIFT

    @Test
    fun walkingDownFromTheCarIsNotARun() {
        val s = Scene().go(150, 1.2, -0.1, steps = true).stand(60).go(30, 2.4, -0.15, steps = true).go(150, 1.2, -0.1, steps = true).stand(60)
        assertEquals(listOf(L, R), s.ride().stand(30).ski().stand(60).types())
    }

    @Test
    fun walkingUpToTheLiftIsNotTheRide() {
        val s = Scene().stand(30).go(300, 1.1, 0.12, steps = true)
        val foot = s.t
        val legs = s.stand(30).ride().stand(30).ski().stand(60).legs()
        assertEquals(listOf(L, R), legs.map { it.type })
        assertTrue(legs[0].startMs >= foot - 20_000, "starts ${(foot - legs[0].startMs) / 1000} s too early")
    }

    @Test
    fun aMagicCarpetIsALiftAndTheSameHillOnFootIsAHike() {
        for (steps in listOf(false, true)) {
            val types = Scene().stand(30).go(180, 1.0, 0.18, steps = steps).stand(30).go(60, 5.0, -0.5, heading = 180.0).stand(60).types()
            assertEquals(listOf(if (steps) LegType.CLIMB else L, R), types)
        }
    }

    @Test
    fun aLongQuietClimbIsStillAHike() {
        val types = Scene().stand(30).go(1800, 0.8, 0.12).stand(30).ski().stand(60).types()
        assertEquals(listOf(LegType.CLIMB, R), types)
    }

    @Test
    fun drivingHomeIsNotALift() {
        val short = Scene().ride().stand(30).ski().stand(900).go(30, 7.0, 1.0)
        assertEquals(listOf(L, R), short.types())
        val winding = Scene().ride().stand(30).ski().stand(900)
        repeat(12) { winding.go(20, 10.0, 0.5, heading = if (it % 2 == 0) 80.0 else -80.0) }
        assertEquals(listOf(L, R), winding.types())
    }

    @Test
    fun aWindingDriveUpToTheLiftIsNotTheRide() {
        val s = Scene()
        repeat(12) { s.go(20, 10.0, 0.5, heading = if (it % 2 == 0) 80.0 else -80.0) }
        val on = s.stand(120).t
        val legs = s.ride().stand(30).ski().stand(60).legs()
        assertEquals(listOf(L, R), legs.map { it.type })
        assertTrue(legs[0].startMs >= on - 5_000, "starts ${(on - legs[0].startMs) / 1000} s too early")
    }

    @Test
    fun standingAroundIsNotTheRun() {
        val s = Scene().stand(30).ride().go(5, 3.0)
        s.stand(80).go(4, 2.5, heading = 90.0).stand(20)
        val go = s.t
        val end = s.ski().t
        s.stand(15).go(8, 2.2, heading = 90.0).stand(120)
        val run = s.legs().single { it.type == R }
        assertTrue(run.startMs in go - 2_000..go + 3_000, "starts ${(run.startMs - go) / 1000} s off")
        assertTrue(run.endMs in end - 3_000..end + 3_000, "ends ${(run.endMs - end) / 1000} s off")
    }

    @Test
    fun aStopOnTheWayDownDoesNotCutTheRun() {
        val legs = Scene().stand(30).ride().stand(60).ski().stand(300).ski().stand(120).legs()
        val run = legs.single { it.type == R }
        assertTrue(run.verticalM > 380, "${run.verticalM}")
    }

    @Test
    fun theLevelEndsOfALiftBelongToTheRide() {
        val s = Scene().stand(60)
        val on = s.t
        val off = s.go(40, 2.0).go(300, 2.0, 0.5).go(25, 2.0).t
        val ride = s.stand(60).ski().stand(60).legs().single { it.type == L }
        assertTrue(ride.startMs in on - 5_000..on + 5_000, "on ${(ride.startMs - on) / 1000} s off")
        assertTrue(ride.endMs in off - 5_000..off + 5_000, "off ${(ride.endMs - off) / 1000} s off")
    }
}
