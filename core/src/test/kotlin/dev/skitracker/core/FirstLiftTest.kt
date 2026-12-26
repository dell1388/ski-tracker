package dev.skitracker.core

import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The time the day's first lift ride began. */
class FirstLiftTest {
    private val day = DemoData.season(1, 1_766_000_000_000L, seed = 3).first()
    private val whole: SessionSummary = part(0, Long.MAX_VALUE)
    private val first = assertNotNull(whole.firstLiftMs)

    private fun part(from: Long, to: Long): SessionSummary = SkiAnalyzer.analyze(
        day.gps.filter { it.tMs in from..to }, day.baro.filter { it.tMs in from..to },
        day.jumps.filter { it.takeoffMs in from..to }, day.motion.filter { it.tMs in from..to },
    )

    @Test fun isWhenTheRideBeganNotTheLine() {
        // Three minutes in line, then the chair goes up at 1.2 m/s.
        val d = SyntheticDay()
        val t = assertNotNull(SkiAnalyzer.analyze(d.gps, d.baro).firstLiftMs) - d.gps.first().tMs
        assertTrue(t in 175_000L..200_000L, "$t ms after START")
    }

    @Test fun noLiftNoTime() {
        assertNull(SessionSummary.empty().firstLiftMs)
        assertNull(part(0, first - 60_000).firstLiftMs)
        // Every lift marked as something else.
        val none = Edits.apply(whole, whole.lifts.map { Edit.Mark(it.startMs, it.endMs, Activity.CLIMB) })
        assertEquals(0, none.liftCount)
        assertNull(none.firstLiftMs)
    }

    /** The recording page asks every half a minute: once there, the time must not wander. */
    @Test fun staysPutWhileRecording() {
        val end = whole.lifts.first().endMs
        val seen = (first..end + 600_000 step 30_000).mapNotNull { part(0, it).firstLiftMs }
        assertTrue(seen.size > 15, "shown early in the ride")
        assertTrue(seen.all { abs(it - first) <= 15_000 }, "${seen.map { it - first }}")
    }

    @Test fun oneDayInSeveralRecordings() {
        // Stopped at the top of the first lift, and again later.
        val a = whole.lifts[0].endMs + 30_000
        val b = whole.lifts[4].startMs - 30_000
        val parts = listOf(part(0, a), part(a + 1, b), part(b + 1, Long.MAX_VALUE))
        assertEquals(first, SessionSummary.join(parts.reversed()).firstLiftMs, "in any order")
        // Nothing but a walk in the first one: the time comes from the second.
        val c = first - 60_000
        assertTrue(abs(SessionSummary.join(listOf(part(0, c), part(c + 1, Long.MAX_VALUE))).firstLiftMs!! - first) <= 15_000)
    }

    @Test fun followsEdits() {
        val ride = whole.lifts[0]
        fun with(vararg e: Edit) = Edits.apply(whole, e.toList()).firstLiftMs
        // Its start moved by hand.
        val later = Edits.nearest(whole.track, ride.startMs + 90_000)
        assertEquals(later, with(Edit.Mark(later, ride.endMs, Activity.LIFT, ride.startMs, ride.endMs)))
        // Not a lift after all: the next one counts.
        assertEquals(whole.lifts[1].startMs, with(Edit.Mark(ride.startMs, ride.endMs, Activity.WALKING)))
        // A lift that was missed, put in before it.
        val a = whole.track[1].tMs
        assertEquals(a, with(Edit.Mark(a, whole.track[60].tMs, Activity.LIFT)))
        // The start of the day cut off.
        assertEquals(whole.lifts[1].startMs, with(Edit.Trim(ride.endMs + 1_000, whole.endMs)))
    }

    @Test fun isInTheSavedSummaryToo() {
        val f = File.createTempFile("digest", "")
        try {
            DayDigest.write(f, "key", DayRecord("1", whole))
            assertEquals(first, DayDigest.read(f, "1", "key") { emptyList() }!!.summary.firstLiftMs)
        } finally { f.delete() }
    }
}
