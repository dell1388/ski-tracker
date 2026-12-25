package dev.skitracker.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A day recorded in several goes counts as one, and the time between them as nothing. */
class OneDayTest {
    private val day = DemoData.season(1, 1_766_000_000_000L, seed = 3).first()
    private val whole = SkiAnalyzer.analyze(day.gps, day.baro, day.jumps, day.motion)

    private fun part(from: Long, to: Long) = SkiAnalyzer.analyze(
        day.gps.filter { it.tMs in from..to }, day.baro.filter { it.tMs in from..to },
        day.jumps.filter { it.takeoffMs in from..to }, day.motion.filter { it.tMs in from..to },
    )

    /** Middle of the queue before the [n]th lift. */
    private fun queue(n: Int): Long = whole.lifts[n].let { it.startMs - (it.waitS * 500).toLong() }

    @Test
    fun stoppingAtTheBottomLosesNothing() {
        val cut = queue(5)
        val s = SessionSummary.join(listOf(part(0, cut), part(cut + 1, Long.MAX_VALUE)))
        assertEquals(whole.runCount, s.runCount)
        assertEquals(whole.liftCount, s.liftCount)
        assertTrue(abs(whole.totalVerticalM - s.totalVerticalM) < 0.01 * whole.totalVerticalM)
        assertTrue(abs(whole.runDistanceM - s.runDistanceM) < 0.01 * whole.runDistanceM)
        assertEquals(whole.topSpeedMps, s.topSpeedMps, 0.5)
        assertEquals(whole.jumpCount, s.jumpCount)
        assertTrue(abs(whole.turns.size - s.turns.size) <= 0.02 * whole.turns.size)
        assertEquals(whole.track.size, s.track.size)
        assertTrue(s.track.zipWithNext().all { (a, b) -> a.tMs < b.tMs })
        assertTrue(s.force.tMs.toList().zipWithNext().all { (a, b) -> a <= b })
    }

    @Test
    fun whatHappensWhileStoppedCountsAsNothing() {
        // Off from the middle of one queue to the top of a later lift: runs and rides in between were not recorded.
        val a = queue(4)
        val b = whole.lifts[8].endMs + 30_000
        val s = SessionSummary.join(listOf(part(0, a), part(b, Long.MAX_VALUE)))
        val one = part(0, a)
        val two = part(b, Long.MAX_VALUE)
        assertEquals(one.runCount + two.runCount, s.runCount)
        assertEquals(one.runDistanceM + two.runDistanceM, s.runDistanceM, 0.01)
        assertTrue(s.legs.none { it.startMs < a && it.endMs > b }, "no leg across the stop")
        assertTrue(s.legs.none { it.startMs - it.waitS * 1000 < b && it.startMs >= b }, "no queue across it")
        assertEquals(1, s.pauses.size)
        val off = (b - a) / 1000.0
        val full = (s.legs.last().endMs - s.legs.first().startMs) / 1000.0
        assertEquals(full - off, s.activeS, 5.0)
        // The timeline has a hole there, and is whole on both sides.
        val spans = Timeline.of(s)
        assertTrue(spans.none { it.endMs > a + 1000 && it.startMs < b - 1000 })
        assertEquals(s.totalTimeS - off, spans.sumOf { it.durationS }, 5.0)
        assertEquals(null, Timeline.at(spans, (a + b) / 2))
        // Nothing downstream trips over it.
        Insights.highlights(s); Insights.verticalByHour(s); Insights.speedHistogram(s); Gpx.write(s)
    }

    @Test
    fun manyShortRecordingsAndEmptyOnes() {
        val empty = SkiAnalyzer.analyze(emptyList())
        assertEquals(0, SessionSummary.join(listOf(empty, empty)).runCount)
        assertEquals(whole, SessionSummary.join(listOf(empty, whole, empty)))
        val cuts = listOf(0L, queue(2), queue(5), queue(9), Long.MAX_VALUE)
        val s = SessionSummary.join(cuts.zipWithNext().map { (a, b) -> part(a + 1, b) }.shuffled())
        assertEquals(whole.runCount, s.runCount)
        assertEquals(3, s.pauses.size)
    }

    @Test
    fun aTrimMadeAtLunchDoesNotHideTheAfternoon() {
        val a = queue(4)
        val b = queue(6)
        val s = SessionSummary.join(listOf(part(0, a), part(b, Long.MAX_VALUE)))
        val end = whole.runs[2].endMs
        val trim = Edit.Trim(whole.startMs, end, a + 60_000)
        assertEquals(listOf<Edit>(trim), Edits.parse(Edits.format(listOf(trim))))
        assertEquals(listOf<Edit>(Edit.Trim(1, 2)), Edits.parse("trim 1 2")) // as saved by older versions
        val t = Edits.apply(s, listOf(trim))
        assertEquals(3 + part(b, Long.MAX_VALUE).runCount, t.runCount)
        assertEquals(3, Edits.apply(s, listOf(trim.copy(madeMs = 0))).runCount)
    }

    @Test
    fun aWholeDayIsQuickToWorkOut() {
        // 8 h at 5 fixes a second.
        val t0 = 1_766_000_000_000L
        val n = 8 * 3600 * 5
        val gps = List(n) { i -> GpsFix(t0 + i * 200L, 39.6 + (i % 9000) * 1e-6, -105.9, 3000 - 300 * abs((i % 9000) / 4500.0 - 1), 8.0, 5.0, 8.0) }
        val baro = List(8 * 3600) { i -> PressureSample(t0 + i * 1000L, Geo.altToPressureHPa(3000 - 300 * abs((i * 5 % 9000) / 4500.0 - 1))) }
        val motion = List(n) { i -> MotionSample(t0 + i * 200L, 40.0 * kotlin.math.sin(i / 8.0), 1.2, 1.5) }
        SkiAnalyzer.analyze(gps, baro, emptyList(), motion)
        val a = System.nanoTime()
        SkiAnalyzer.analyze(gps, baro, emptyList(), motion)
        val ms = (System.nanoTime() - a) / 1e6
        println("COST full day: $ms ms")
        assertTrue(ms < 5_000)
    }
}
