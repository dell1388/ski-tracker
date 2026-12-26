package dev.skitracker.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Faults halfway through a day of four runs, 41 turns each. Before 0.22 each of these ended the turns for the day. */
class MotionFaultsTest {
    private val sim = ImuSim(3).apply { stand(10.0); repeat(4) { turns(40, 1.8, 45.0, 10.0); stand(15.0); lift(200.0) } }
    private val ev = sim.imu.toList()
    private val half = ev[ev.size / 2].tUs

    private fun feed(ev: List<RawLog.Vec>): List<MotionSample> { val f = MotionFeed(); return ev.flatMap { f.on(it) } + f.drain() }
    private fun perRun(m: List<MotionSample>) = SkiAnalyzer.analyze(sim.gps, sim.baro, motion = m).let { s -> s.runs.map { TurnStats.of(s, it).count } }
    private val clean = perRun(feed(ev))

    /** Runs keep their turns; one reading may cost up to [lose] turns in the run it's in. */
    private fun check(name: String, ev: List<RawLog.Vec>, lose: Int = 1) {
        val got = perRun(feed(ev))
        assertEquals(clean.size, got.size, name)
        for ((c, g) in clean.zip(got)) assertTrue(abs(c - g) <= lose, "$name: $got, without the fault $clean")
    }

    /** Changes the first reading of [type] after each of [at]. */
    private fun with(type: Int, at: List<Long>, f: (RawLog.Vec) -> RawLog.Vec): List<RawLog.Vec> {
        val out = ev.toMutableList()
        for (t in at) { val i = ev.indexOfFirst { it.tUs >= t && it.type == type }; out[i] = f(ev[i]) }
        return out
    }

    @Test fun theDayItselfIsFine() = assertTrue(clean.size == 4 && clean.all { it in 39..42 }, "$clean")

    @Test
    fun oneBrokenReading() {
        // On the lift, and in the middle of the third run.
        val run = sim.turns[100].startMs * 1000
        for (type in listOf(RawLog.ACCEL, RawLog.GYRO)) {
            for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, 1e30f, -1e30f)) check("sensor $type says $bad", with(type, listOf(half, run)) { it.copy(y = bad) })
            for (s in listOf(3600L, 60L, 2L, -2L, -60L, -3600L)) check("sensor $type is $s s off once", with(type, listOf(half, run)) { it.copy(tUs = it.tUs + s * 1_000_000) }, lose = 3)
        }
    }

    @Test
    fun readingsHandedOverInStretches() {
        for (ms in listOf(100L, 400L, 1000L, 5000L, 10_000L)) for (accelFirst in listOf(true, false)) {
            val late = ev.filter { it.tUs < half } + ev.filter { it.tUs >= half }.groupBy { it.tUs / 1000 / ms }.toSortedMap().values
                .flatMap { b -> b.sortedBy { if (accelFirst) it.type else -it.type } }
            check("$ms ms at a time", late)
        }
    }

    @Test
    fun aShortGyroscopePauseCostsNothingAfterIt() {
        // Up to 0.21: one slice without a turning rate, and every turn after it was thrown away.
        for (ms in listOf(250L, 400L, 600L, 2000L)) check("pause of $ms ms", ev.filter { it.type == RawLog.ACCEL || it.tUs !in half..half + ms * 1000 })
        for (ms in listOf(250L, 400L, 2000L)) check("starts $ms ms late", ev.filter { it.type == RawLog.ACCEL || it.tUs > ev[0].tUs + ms * 1000 })
        // As already recorded: the day's own file is enough.
        val holed = feed(ev).mapIndexed { i, m -> if (i % 700 == 0) m.copy(yawDps = Double.NaN) else m }
        assertTrue(clean.zip(perRun(holed)).all { (a, b) -> abs(a - b) <= 2 }, "${perRun(holed)}")
    }

    @Test
    fun gyroscopeGoneForAWhile() {
        val back = sim.turns[80].startMs * 1000 - 5_000_000 // just before the third run
        val got = perRun(feed(ev.filter { it.type == RawLog.ACCEL || it.tUs !in ev[ev.size / 8].tUs..back }))
        assertTrue(got[1] == 0 && got[2] >= clean[2] - 1 && got[3] == clean[3], "$got")
    }

    @Test
    fun sensorsOnDifferentClocksStillGiveTurns() = check("gyro clock 2 h behind", ev.map { if (it.type == RawLog.GYRO) it.copy(tUs = it.tUs - 7_200_000_000) else it })

    @Test
    fun inOrderChangesNothing() {
        val p = MotionProcessor()
        val direct = ev.mapNotNull { if (it.type == RawLog.GYRO) { p.onGyro(it.tUs, it.x.toDouble(), it.y.toDouble(), it.z.toDouble()); null } else p.onAccel(it.tUs, it.x.toDouble(), it.y.toDouble(), it.z.toDouble()) }
        assertEquals(direct, feed(ev))
    }

    // ---- making them again from the raw log -------------------------------------------------

    private fun raw(ev: List<RawLog.Vec>) = ByteArrayOutputStream().also { o -> RawLog.Writer(o).use { w -> ev.forEach { w.vec(it.type, it.tUs, it.x, it.y, it.z) } } }.toByteArray()

    @Test
    fun aSpoiledDayComesBackFromTheRawLog() {
        val bytes = raw(with(RawLog.ACCEL, listOf(half)) { it.copy(x = Float.NaN) })
        // What 0.21 wrote: fine up to the reading, then no turning rate and "NaN" for the force.
        val lines = feed(ev).map { SessionCsv.motionLine(if (it.tMs * 1000 < half) it else it.copy(yawDps = Double.NaN, loadG = Double.NaN)) }
        val recorded = SessionCsv.parseMotion(lines.asSequence())
        assertEquals(listOf(0, 0), perRun(recorded).drop(2))
        val merged = MotionRebuild.merge(recorded, MotionRebuild.fromRaw(listOf({ ByteArrayInputStream(bytes) })))
        val got = perRun(SessionCsv.parseMotion(merged.asSequence().map(SessionCsv::motionLine)))
        assertTrue(clean.zip(got).all { (a, b) -> abs(a - b) <= 1 }, "$got")
        // A log cut short by a kill gives what it has; the rest stays as recorded.
        val part = MotionRebuild.merge(feed(ev), MotionRebuild.fromRaw(listOf({ ByteArrayInputStream(bytes.copyOf(bytes.size / 3)) })))
        assertEquals(clean, perRun(part))
        assertTrue(part.zipWithNext().all { (a, b) -> b.tMs > a.tMs })
    }

    @Test
    fun aRawLogThatStartedLateOnlyReplacesItsOwnTime() {
        val m = MotionRebuild.merge(feed(ev), MotionRebuild.fromRaw(listOf({ ByteArrayInputStream(raw(ev.filter { it.tUs >= half })) })))
        assertEquals(clean, perRun(m))
        assertEquals(feed(ev).size.toDouble(), m.size.toDouble(), 10.0)
    }

    // ---- noticing a sensor that went quiet -----------------------------------------------------

    private fun MotionWatch.tenSeconds(from: Long, accelHz: Int = 50, gyroHz: Int = 50, frozen: Boolean = false, shake: Double = 8.0): List<MotionWatch.Which> {
        for (i in 0 until 500) {
            if (i % (50 / accelHz) == 0) onAccel(0.0, 0.0, 9.8 + if (i % 2 == 0) shake else -shake)
            if (gyroHz > 0 && i % (50 / gyroHz) == 0) if (frozen) onGyro(0.0, 0.0, 0.0) else onGyro(i * 0.001, 0.1, from * 1e-9)
        }
        return check(from + 10_000)
    }

    @Test
    fun aQuietSensorIsSwitchedOnAgain() {
        for (how in listOf("silent", "frozen", "slow")) {
            val w = MotionWatch(0, hasAccel = true, hasGyro = true)
            var t = 0L
            fun go(bad: Boolean) = w.tenSeconds(t, gyroHz = if (!bad || how == "frozen") 50 else if (how == "slow") 2 else 0, frozen = bad && how == "frozen").also { t += 10_000 }
            repeat(30) { assertEquals(emptyList(), go(false)) }
            val asked = (1..18).map { go(true) }
            assertEquals(listOf(MotionWatch.Which.GYRO), asked[1], how)
            // Not every ten seconds: about once a minute.
            assertEquals(3, asked.count { it.isNotEmpty() }, how)
            assertTrue(w.lostMs() in 299_000..310_000, "$how ${w.lostMs()}")
            assertEquals(emptyList(), go(false))
            assertEquals(0L, w.lostMs())
        }
    }

    @Test
    fun lyingStillIsNotAFault() {
        val w = MotionWatch(0, hasAccel = true, hasGyro = true)
        for (i in 0 until 60) assertEquals(emptyList(), w.tenSeconds(i * 10_000L, frozen = true, shake = 0.05))
        assertEquals(0L, w.lostMs())
    }

    @Test
    fun aPhoneWithoutAGyroscopeIsLeftAlone() {
        val w = MotionWatch(0, hasAccel = true, hasGyro = false)
        for (i in 0 until 30) assertEquals(emptyList(), w.tenSeconds(i * 10_000L, gyroHz = 0))
        assertEquals(0L, w.lostMs())
    }
}
