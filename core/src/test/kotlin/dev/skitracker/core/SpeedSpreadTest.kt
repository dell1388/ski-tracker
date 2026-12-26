package dev.skitracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The time at speed curve, [Insights.speedSpread]. */
class SpeedSpreadTest {
    /** One run with these speeds, [everyMs] apart. */
    private fun runAt(speeds: List<Double>, everyMs: Long = 1000L): SessionSummary {
        val pts = speeds.mapIndexed { i, v -> TrackPoint(i * everyMs, 46.0 - i * 1e-4, 7.0, 2000.0 - i, v) }
        val leg = Leg(LegType.RUN, pts.first().tMs, pts.last().tMs, pts.first().altM, pts.last().altM, 1000.0, speeds.max(), pts.last().tMs / 1000.0, emptyList())
        return SessionSummary(pts.first().tMs, pts.last().tMs, listOf(leg), pts, AltitudeSource.GPS)
    }

    private fun area(c: List<ChartPoint>) = c.zipWithNext().sumOf { (a, b) -> (b.x - a.x) * (a.y + b.y) / 2 }

    @Test
    fun timeAtSpeedAddsUpAndEndsAtTheTopSpeed() {
        // Faster than the 27.5 m/s where the old bars lumped everything together.
        val day = runAt((0..600).map { 17 + 14 * kotlin.math.sin(it / 7.0) })
        val c = Insights.speedSpread(day)
        assertEquals(600.0, area(c), 3.0)
        assertEquals(day.track.maxOf { it.speedMps }, c.last().x, 1e-9)
        assertTrue(c.last().x > 30 && c.all { it.y >= 0 && it.x >= Insights.SPREAD_MIN_MPS })
        assertTrue(c.zipWithNext().all { (a, b) -> b.x > a.x && b.x - a.x <= Insights.SPREAD_STEP_MPS + 1e-9 }, "fine steps")
    }

    @Test
    fun timeAtSpeedSharesTheTimeBetweenPoints() {
        // 2 to 22 m/s in jumps of 5 a second: the same time at every speed, none only at the points.
        val flat = Insights.speedSpread(runAt((0..400).map { i -> val k = i % 8; 2 + 5.0 * if (k <= 4) k else 8 - k }), smoothMps = 0.0)
        for (p in flat.filter { it.x in 2.2..21.8 }) assertEquals(400 / 20.0, p.y, 0.3, "at ${p.x}")
        assertTrue(flat.filter { it.x < 1.8 }.all { it.y == 0.0 }, "nothing at speeds not skied")
    }

    @Test
    fun timeAtSpeedFindsASteadySpeedAndIgnoresStanding() {
        val c = Insights.speedSpread(runAt(List(100) { 0.0 } + List(200) { 12.3 } + List(50) { 20.0 }))
        assertEquals(12.3, c.maxBy { it.y }.x, 0.11)
        assertEquals(250.0, area(c), 4.0)
        assertTrue(c.filter { it.x in 14.5..18.0 }.all { it.y < 1 }, "the smoothing stays close by")
        assertTrue(Insights.speedSpread(runAt(List(50) { 0.5 })).isEmpty())
    }

    @Test
    fun timeAtSpeedIsTheSameAtAnyGpsRate() {
        fun v(t: Double) = 12 + 6 * kotlin.math.sin(t / 9) + 3 * kotlin.math.sin(t / 3.1)
        val one = Insights.speedSpread(runAt((0..900).map { v(it.toDouble()) }))
        val five = Insights.speedSpread(runAt((0..4500).map { v(it / 5.0) }, 200L))
        assertEquals(area(one), area(five), 3.0)
        for (p in one.filter { it.x in 5.0..19.0 }) {
            val q = five.minBy { kotlin.math.abs(it.x - p.x) }
            assertEquals(p.y, q.y, 8.0, "at ${p.x}")
        }
    }
}
