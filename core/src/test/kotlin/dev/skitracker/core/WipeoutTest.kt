package dev.skitracker.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Wipeouts against the pocket simulator. Its falls and stops are made up: no real one was recorded yet. */
class WipeoutTest {

    /** A run with [middle] halfway down it. */
    private fun run(seed: Int, chatter: Double = 0.35, speed: Double = 12.0, gpsHz: Int = 1, n: Int = 25, middle: ImuSim.() -> Unit) =
        ImuSim(seed, chatterG = chatter, gpsHz = gpsHz).apply {
            stand(15.0); turns(n, 1.8, 45.0, speed); middle(); turns(n, 1.8, 45.0, speed); stop(2.5)
        }

    private fun ImuSim.count() = summary().wipeouts.size

    private fun never(name: String, chatter: Double = 0.35, speed: Double = 12.0, n: Int = 25, middle: ImuSim.() -> Unit) {
        for (seed in 1..8) assertEquals(0, run(seed, chatter, speed, n = n, middle = middle).count(), "$name, seed $seed")
    }

    @Test fun findsAFall() {
        for (seed in 1..8) for (hz in listOf(1, 5)) {
            var at = 0L
            val sim = run(seed, gpsHz = hz) { at = nowMs; fall(6.0) }
            val s = sim.summary()
            val w = s.wipeouts.singleOrNull() ?: error("seed $seed, $hz Hz: ${s.falls}")
            assertTrue(abs(w.tMs - at) < 1_000, "at the jolt, not ${w.tMs - at} ms off")
            assertTrue(w.speedMps in 10.0..14.0, "going into it: ${w.speedMps}")
            assertTrue(w.joltG in 4.0..9.0, "${w.joltG} g")
            assertTrue(w.stoppedS in 17.0..25.0, "down for ${w.stoppedS} s")
            assertEquals(listOf(w), s.wipeoutsIn(s.runs.single { it.startMs < w.tMs && it.endMs > w.tMs }))
        }
    }

    @Test fun slowAndFastFalls() {
        for (seed in 1..6) {
            assertEquals(1, run(seed, speed = 5.0) { fall(5.0, slideS = 1.0) }.count(), "slow, seed $seed")
            assertEquals(1, run(seed, speed = 20.0) { fall(8.0, slideS = 5.0) }.count(), "long slide, seed $seed")
        }
    }

    @Test fun eachFallOnce() {
        for (seed in 1..6) {
            val sim = run(seed) {
                fall(6.0, downS = 30.0)
                turns(10, 1.8, 45.0, 12.0)
                fall(6.0)
                // Falls over again while getting up: still the same wipeout.
                jolt(5.0); stand(20.0)
            }
            assertEquals(2, sim.count(), "seed $seed")
        }
    }

    /** GPS speed runs late on many phones. */
    @Test fun lateGps() {
        for (seed in 1..6) for (late in listOf(-500L, 1_000L, 1_500L)) {
            val sim = run(seed) { fall(6.0) }
            val s = SkiAnalyzer.analyze(sim.gps.map { it.copy(tMs = it.tMs + late) }, sim.baro, motion = sim.motion())
            assertEquals(1, s.wipeouts.size, "seed $seed, $late ms")
        }
    }

    @Test fun hardStopIsNoFall() = never("stop") { stop(1.5) }
    @Test fun icyStopIsNoFall() = never("ice") { stop(2.5, scrapeG = 1.0) }
    @Test fun roughDayStopIsNoFall() = never("rough", chatter = 0.9, n = 100) { stop(2.0, scrapeG = 1.1) }
    @Test fun bumpSkiedOutIsNoFall() = never("bump") { jolt(6.0); straight(10.0, 12.0) }
    @Test fun bumpWellBeforeAStopIsNoFall() = never("bump, then stop") { jolt(6.0); straight(6.0, 12.0); stop(1.5) }
    @Test fun phoneDroppedWhileStandingIsNoFall() = never("drop") { stop(2.0); jolt(8.0); stand(20.0) }
    @Test fun sittingDownAfterAStopIsNoFall() = never("sit") { stop(2.0, standS = 2.5); jolt(5.0); stand(30.0) }
    @Test fun quickRecoveryIsNoFall() = never("up again") { fall(5.0, slideS = 1.5, downS = 1.0) }

    /** On a rough day the same blow has to stand out more. */
    @Test fun needGrowsWithTheDaysBumps() {
        fun need(chatter: Double): Double {
            val sim = run(3, chatter, n = 100) { straight(5.0, 12.0) }
            val s = sim.summary()
            return WipeoutDetector.need(sim.motion(), s.track, s.runs)
        }
        val smooth = need(0.2); val rough = need(1.0)
        assertTrue(smooth in 2.5..2.9 && rough > smooth + 0.5 && rough <= 5.0, "$smooth, $rough")
    }

    /** A chair stopping short throws you about too. */
    @Test fun liftStoppingIsNoFall() {
        for (seed in 1..4) {
            val sim = ImuSim(seed).apply {
                stand(10.0); turns(30, 1.8, 45.0, 12.0); stop(2.5)
                lift(80.0); jolt(6.0); stand(40.0); lift(120.0)
                turns(30, 1.8, 45.0, 12.0); stop(2.5)
            }
            assertEquals(0, sim.count(), "seed $seed")
        }
    }

    /** Falling at the very end of a run, or as the last thing recorded. */
    @Test fun atTheEndOfTheRun() {
        for (seed in 1..6) {
            val sim = ImuSim(seed).apply { stand(10.0); turns(40, 1.8, 45.0, 12.0); fall(6.0, slideS = 1.0, downS = 8.0) }
            assertEquals(1, sim.count(), "seed $seed")
        }
    }

    /** What motion.csv keeps is enough: no gyroscope, no raw log, rounded numbers. */
    @Test fun fromAStoredDay() {
        val sim = run(2) { fall(6.0) }
        val stored = SessionCsv.parseMotion(sim.motion(hasGyro = false).map(SessionCsv::motionLine).asSequence())
        assertEquals(1, sim.summary(stored).wipeouts.size)
        assertEquals(0, sim.summary(emptyList()).wipeouts.size, "without motion data nobody can tell")
    }

    @Test fun joinsAndFollowsEdits() {
        val one = run(1) { fall(6.0) }.summary()
        val sim = run(2) { fall(6.0) }
        val shift = one.endMs + 600_000 - sim.t0
        val two = SkiAnalyzer.analyze(sim.gps.map { it.copy(tMs = it.tMs + shift) }, sim.baro.map { it.copy(tMs = it.tMs + shift) }, motion = sim.motion().map { it.copy(tMs = it.tMs + shift) })
        val day = SessionSummary.join(listOf(two, one))
        assertEquals(one.wipeouts + two.wipeouts, day.wipeouts)
        assertEquals(2, day.wipeouts.size)
        val w = one.wipeouts.single()
        val r = one.runs.single()
        assertEquals(0, Edits.apply(one, listOf(Edit.Mark(r.startMs, r.endMs, Activity.LIFT))).wipeouts.size, "not skiing after all")
        assertEquals(0, Edits.apply(one, listOf(Edit.Trim(r.startMs, w.tMs - 20_000, 0))).wipeouts.size, "cut off")
    }

    @Test fun demoDaysHaveNone() {
        for (d in DemoData.season(5, 1_766_000_000_000L, seed = 3)) {
            val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps, d.motion)
            assertTrue(s.wipeouts.isEmpty(), "${s.wipeouts}")
        }
    }
}
