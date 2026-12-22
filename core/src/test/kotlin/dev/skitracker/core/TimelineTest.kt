package dev.skitracker.core

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TimelineTest {
    private val start = java.time.ZonedDateTime.of(2026, 12, 19, 9, 0, 0, 0, ZoneId.of("America/Denver")).toInstant().toEpochMilli()
    private val d = DemoData.generateDay(start, seed = 2)
    private val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps)
    private val spans = Timeline.of(s)

    @Test
    fun coversTheDayWithoutGaps() {
        assertEquals(s.track.first().tMs, spans.first().startMs)
        assertEquals(s.track.last().tMs, spans.last().endMs)
        assertTrue(spans.zipWithNext().all { (a, b) -> a.endMs == b.startMs }, "back to back")
        val total = spans.sumOf { it.durationS }
        assertEquals((s.track.last().tMs - s.track.first().tMs) / 1000.0, total, 1.0)
    }

    @Test
    fun findsTheOtherStates() {
        val t = Timeline.totals(spans)
        println("TIMELINE " + t.mapValues { (it.value / 60).toInt() })
        assertEquals(s.runTimeS, t[Activity.SKIING]!!, 1.0)
        assertEquals(s.liftTimeS, t[Activity.LIFT]!! + t[Activity.CLIMB]!!, 1.0)
        assertTrue(t[Activity.LIFT_LINE]!! > 0)
        assertTrue(t[Activity.WALKING]!! > 60, "walking ${t[Activity.WALKING]}")
        assertTrue(t[Activity.STANDING]!! > 60, "standing ${t[Activity.STANDING]}")
        // The demo day has a 35–55 min lunch.
        assertTrue(spans.any { it.activity == Activity.BREAK && it.durationS >= 30 * 60 }, "lunch break")
    }
}
