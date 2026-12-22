package dev.skitracker.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Turns, g-force and the filled-in map line against the pocket simulator ([ImuSim]). */
class MotionTest {

    private fun sim(
        seed: Int, n: Int, turnS: Double, swing: Double, speed: Double, pitch: Double = 12.0,
        follow: Double = 1.0, chatter: Double = 0.35, rock: Double = 6.0, bias: Double = 0.003, gpsHz: Int = 1,
    ) = ImuSim(seed, follow, chatter, rock, bias, gpsHz).apply {
        stand(15.0); turns(n, turnS, swing, speed, pitch); straight(10.0, speed, pitch); stand(15.0)
    }

    private fun check(name: String, countTol: Double = 0.07, gTol: Double = 0.25, make: (Int) -> ImuSim) {
        var truth = 0; var got = 0; var right = 0; var gErr = 0.0
        for (seed in 1..6) {
            val sim = make(seed)
            val s = sim.summary()
            val found = s.runs.flatMap { TurnStats.of(s, it).turns }
            truth += sim.turns.size; got += found.size
            for (t in sim.turns) {
                val m = found.firstOrNull { (t.startMs + t.endMs) / 2 in it.startMs..it.endMs } ?: continue
                if (m.left == t.left) right++
                gErr += abs(m.peakG - t.peakG)
            }
        }
        assertEquals(1.0, got / truth.toDouble(), countTol, "$name: turn count")
        assertTrue(right >= truth * 0.95, "$name: $right of $truth turns the right way")
        assertTrue(gErr / right < gTol, "$name: g off by ${gErr / right}")
    }

    @Test fun longCarves() = check("long") { sim(it, 40, 3.0, 50.0, 14.0) }
    @Test fun shortTurns() = check("short") { sim(it, 60, 1.0, 35.0, 8.0) }
    @Test fun veryShortTurns() = check("very short") { sim(it, 60, 0.7, 25.0, 7.0) }
    @Test fun gentleGreenRun() = check("gentle") { sim(it, 30, 4.5, 35.0, 7.0, pitch = 7.0) }
    @Test fun jacketPocket() = check("jacket") { sim(it, 60, 1.4, 35.0, 9.0, follow = 0.45) }
    @Test fun roughSnow() = check("rough") { sim(it, 50, 1.8, 45.0, 11.0, chatter = 0.9) }
    @Test fun phoneRollingAround() = check("loose") { sim(it, 50, 1.8, 45.0, 11.0, rock = 25.0) }
    @Test fun badlyCalibratedGyro() = check("bias") { sim(it, 50, 1.8, 45.0, 11.0, bias = 0.015) }
    @Test fun trailBends() = check("bends") {
        ImuSim(it).apply { stand(15.0); turns(40, 1.8, 45.0, 11.0, bendDegPerS = 6.0); stand(15.0) }
    }

    @Test
    fun noTurnsWithoutTurning() {
        for (seed in 1..5) {
            val s = ImuSim(seed).apply { stand(10.0); straight(90.0, 15.0); stand(10.0); lift(250.0) }.summary()
            assertTrue(s.runs.isNotEmpty() && s.lifts.isNotEmpty())
            assertEquals(0, s.turns.size, "seed $seed")
        }
    }

    @Test
    fun skatingOnTheFlatIsNotTurning() {
        for (seed in 1..5) {
            val s = ImuSim(seed).apply { stand(10.0); straight(40.0, 10.0); skate(60.0); straight(30.0, 12.0); stand(10.0) }.summary()
            // About 66 strides; a few at the ends, still on the slope, can slip through.
            assertTrue(s.turns.size <= 8, "seed $seed: ${s.turns.size}")
        }
    }

    @Test
    fun standingStillIsOneG() {
        val m = ImuSim(2).apply { stand(60.0) }.motion()
        assertTrue(m.drop(10).all { abs(it.loadG - 1) < 0.05 && abs(it.yawDps) < 15 })
    }

    @Test
    fun snowChatterAloneIsNotForce() {
        val m = ImuSim(3, chatterG = 0.9).apply { stand(10.0); straight(120.0, 15.0) }.motion()
        val mid = m.subList(m.size / 3, m.size - 5).map { it.loadG }.average()
        assertEquals(1.0, mid, 0.12)
    }

    @Test
    fun noGyroscopeStillGivesForceButNoTurns() {
        val sim = sim(4, 40, 1.8, 45.0, 11.0)
        val s = sim.summary(sim.motion(hasGyro = false))
        assertTrue(s.hasMotion)
        assertEquals(0, s.turns.size)
        assertTrue(TurnStats.ofDay(s).hardestKnockG > 1.5)
    }

    @Test
    fun sensorGapStartsOver() {
        val p = MotionProcessor()
        val a = ImuSim(5).apply { stand(5.0) }.imu
        a.forEach { if (it.type == RawLog.GYRO) p.onGyro(it.tUs, it.x.toDouble(), it.y.toDouble(), it.z.toDouble()) else p.onAccel(it.tUs, it.x.toDouble(), it.y.toDouble(), it.z.toDouble()) }
        // The phone comes back a minute later (its first second is the simulated shuffle to a stop) lying the other way up.
        val out = a.mapNotNull { r ->
            val t = r.tUs + 60_000_000
            if (r.type == RawLog.GYRO) { p.onGyro(t, 0.0, 0.0, 0.0); null } else p.onAccel(t, -r.x.toDouble(), -r.y.toDouble(), -r.z.toDouble())
        }
        assertTrue(out.size > 20 && out.drop(8).all { abs(it.loadG - 1) < 0.1 })
    }

    @Test
    fun csvAndRawLogRoundTrip() {
        val sim = sim(6, 30, 1.8, 45.0, 11.0)
        val m = sim.motion()
        val back = SessionCsv.parseMotion(sequenceOf(SessionCsv.MOTION_HEADER) + m.asSequence().map(SessionCsv::motionLine))
        assertEquals(m.size, back.size)
        assertEquals(sim.summary(m).turns.size, sim.summary(back).turns.size)
        // No-gyro rows keep their blank.
        assertTrue(SessionCsv.parseMotion(sequenceOf("5,,1.00,1.1")).single().yawDps.isNaN())

        // The raw log alone is enough to rebuild all of it, for retuning later.
        val buf = ByteArrayOutputStream()
        RawLog.Writer(buf).use { w -> sim.imu.forEach { w.vec(it.type, it.tUs, it.x, it.y, it.z) } }
        assertEquals(m, MotionProcessor.replay(RawLog.read(ByteArrayInputStream(buf.toByteArray()))))
    }

    @Test
    fun oldDaysWithoutMotionStillWork() {
        val sim = sim(7, 30, 1.8, 45.0, 11.0)
        val s = sim.summary(emptyList())
        assertTrue(!s.hasMotion && s.turns.isEmpty())
        assertEquals(Fatigue.Verdict.TOO_FEW, Fatigue.of(s).verdict)
        assertTrue(TurnStats.ofDay(s).rhythm.isNaN())
        // Motion data changes nothing else.
        assertEquals(s.legs, sim.summary().legs)
        assertEquals(s.track, sim.summary().track)
    }

    // ---- filled-in map line --------------------------------------------------------------

    /** RMS distance (m) between a line and the true path, after taking out the GPS's own error. */
    private fun shapeError(sim: ImuSim, fixes: List<TrackPoint>, tMs: LongArray, lat: DoubleArray, lon: DoubleArray): Double {
        val kx = 111_320.0 * cos(Math.toRadians(39.6))
        fun idx(t: Long) = ((t - sim.t0) / 20).toInt().coerceIn(0, sim.pathX.size - 1)
        val ft = fixes.map { it.tMs }.toLongArray()
        val ex = DoubleArray(fixes.size) { (fixes[it].lon + 106.0) * kx - sim.pathX[idx(ft[it])] }
        val ey = DoubleArray(fixes.size) { (fixes[it].lat - 39.6) * 111_320.0 - sim.pathY[idx(ft[it])] }
        var ss = 0.0
        for (i in tMs.indices) {
            val dx = (lon[i] + 106.0) * kx - sim.pathX[idx(tMs[i])] - Filters.interp(ft, ex, tMs[i])
            val dy = (lat[i] - 39.6) * 111_320.0 - sim.pathY[idx(tMs[i])] - Filters.interp(ft, ey, tMs[i])
            ss += dx * dx + dy * dy
        }
        return sqrt(ss / tMs.size)
    }

    private fun runFixes(s: SessionSummary) = s.runs.first().let { r -> s.track.filter { it.tMs in r.startMs..r.endMs } }

    @Test
    fun filledLineFollowsTheTurnsBetweenFixes() {
        for ((turnS, speed) in listOf(1.8 to 11.0, 3.0 to 14.0, 1.0 to 8.0)) for (seed in 1..4) {
            val sim = sim(seed, 40, turnS, 45.0, speed)
            val m = sim.motion(); val s = sim.summary(m); val fixes = runFixes(s)
            val t = fixes.map { it.tMs }.toLongArray()
            val p = TrackFill.fill(fixes, m)
            val lines = shapeError(sim, fixes, p.tMs,
                DoubleArray(p.size) { Filters.interp(t, fixes.map { f -> f.lat }.toDoubleArray(), p.tMs[it]) },
                DoubleArray(p.size) { Filters.interp(t, fixes.map { f -> f.lon }.toDoubleArray(), p.tMs[it]) })
            val c = TrackFill.fill(fixes, emptyList())
            val curve = shapeError(sim, fixes, c.tMs, c.lat, c.lon)
            val filled = shapeError(sim, fixes, p.tMs, p.lat, p.lon)
            assertTrue(filled < lines * 0.65 && filled < curve, "$turnS s turns, seed $seed: filled $filled curve $curve lines $lines")
            assertTrue(p.size > fixes.size * 4.5)
        }
    }

    @Test
    fun filledLineKeepsEveryRealFix() {
        val sim = sim(3, 40, 1.8, 45.0, 11.0)
        val s = sim.summary(); val fixes = runFixes(s)
        val p = TrackFill.fill(fixes, sim.motion())
        val at = p.tMs.withIndex().associate { it.value to it.index }
        for (f in fixes) {
            val i = at[f.tMs]!!
            assertTrue(Geo.distanceM(f.lat, f.lon, p.lat[i], p.lon[i]) < 0.01)
        }
        assertTrue(p.tMs.toList().zipWithNext().all { (a, b) -> b > a })
    }

    @Test
    fun badSensorDataFallsBackToASmoothCurve() {
        val sim = sim(3, 40, 1.8, 45.0, 11.0)
        val s = sim.summary(); val fixes = runFixes(s)
        val rnd = kotlin.random.Random(1)
        // Phone tumbling in a bag: heading is nonsense.
        val junk = sim.motion().map { it.copy(yawDps = 600 * (rnd.nextDouble() - 0.5) + 200) }
        val p = TrackFill.fill(fixes, junk)
        assertTrue(p.sensorShare < 0.1, "trusted junk ${p.sensorShare}")
        val t = fixes.map { it.tMs }.toLongArray()
        // Never wanders off from the straight line between fixes.
        for (i in 0 until p.size) {
            val la = Filters.interp(t, fixes.map { it.lat }.toDoubleArray(), p.tMs[i])
            val lo = Filters.interp(t, fixes.map { it.lon }.toDoubleArray(), p.tMs[i])
            assertTrue(Geo.distanceM(la, lo, p.lat[i], p.lon[i]) < 6.0)
        }
    }

    @Test
    fun gpsGapIsBridgedWithoutSensors() {
        val sim = sim(5, 40, 1.8, 45.0, 11.0)
        val s = sim.summary(); val all = runFixes(s)
        val cut = all.filterIndexed { i, _ -> i !in 20..29 } // 11 s hole
        val p = TrackFill.fill(cut, sim.motion())
        val a = cut[19]; val b = cut[20]
        val span = Geo.distanceM(a.lat, a.lon, b.lat, b.lon)
        for (i in 0 until p.size) if (p.tMs[i] in a.tMs..b.tMs) {
            assertTrue(Geo.distanceM(a.lat, a.lon, p.lat[i], p.lon[i]) <= span * 1.25 + 5)
        }
    }

    @Test
    fun fastGpsIsLeftAlone() {
        val sim = sim(5, 20, 1.8, 45.0, 11.0, gpsHz = 5)
        val fixes = runFixes(sim.summary())
        assertEquals(fixes.size, TrackFill.fill(fixes, sim.motion()).size)
    }
}
