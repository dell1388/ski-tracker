package dev.skitracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AirtimeDetectorTest {

    private fun feed(gs: List<Pair<Long, Double>>): List<Jump> {
        val d = AirtimeDetector()
        val out = gs.mapNotNull { (t, g) -> d.onSample(t, 0.0, 0.0, g * AirtimeDetector.G) }.toMutableList()
        d.flush()?.let { out += it }
        return out
    }

    private fun series(vararg parts: Pair<Int, Double>): List<Pair<Long, Double>> {
        var t = 0L
        val out = ArrayList<Pair<Long, Double>>()
        for ((ms, g) in parts) repeat(ms / 10) { out += t to g; t += 10 }
        return out
    }

    @Test
    fun detectsJumpWithLanding() {
        val j = feed(series(1000 to 1.0, 500 to 0.05, 80 to 3.2, 1000 to 1.0))
        assertEquals(1, j.size)
        assertEquals(0.49, j[0].airtimeS, 0.02)
        assertEquals(3.2, j[0].landingG, 0.01)
    }

    @Test
    fun toleratesGlitchInsideFreefall() {
        val j = feed(series(1000 to 1.0, 300 to 0.05, 30 to 0.7, 300 to 0.05, 80 to 2.5, 1000 to 1.0))
        assertEquals(1, j.size)
        assertEquals(0.63, j[0].airtimeS, 0.03)
    }

    /** Chatter: light for 40 ms, then a hard knock, over and over. */
    @Test
    fun rejectsRoughSnow() {
        val bump = arrayOf(40 to 0.3, 20 to 2.2, 40 to 0.35, 30 to 1.4)
        val rough = Array(40) { bump[it % 4] }
        assertEquals(0, feed(series(1000 to 1.0, *rough, 1000 to 1.0)).size)
    }

    /** The last knock before leaving the snow isn't part of the jump. */
    @Test
    fun countsFromTheLastPush() {
        val j = feed(series(1000 to 1.0, 40 to 0.3, 20 to 1.8, 500 to 0.3, 60 to 6.0, 1000 to 1.0))
        assertEquals(1, j.size)
        assertEquals(1060, j[0].takeoffMs)
        assertEquals(0.49, j[0].airtimeS, 0.02)
    }

    @Test
    fun rejectsShortBlipAndSoftLanding() {
        assertEquals(0, feed(series(1000 to 1.0, 120 to 0.05, 80 to 3.0, 1000 to 1.0)).size)
        assertEquals(0, feed(series(1000 to 1.0, 500 to 0.05, 1000 to 1.1)).size)
    }

    @Test
    fun flushEmitsPendingJump() {
        val d = AirtimeDetector()
        series(500 to 1.0, 400 to 0.05, 100 to 2.0).forEach { (t, g) -> assertNull(d.onSample(t, 0.0, g * AirtimeDetector.G, 0.0)) }
        assertEquals(1, listOfNotNull(d.flush()).size)
    }
}
