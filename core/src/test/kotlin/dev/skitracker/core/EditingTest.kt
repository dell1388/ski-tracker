package dev.skitracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The editor, one tap at a time. */
class EditingTest {
    private val d = DemoData.season(1, 1_766_000_000_000L, seed = 5).first()
    private val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps)
    private val e0 = Editing.of(s, emptyList())

    /** What's saved gives the day on screen. */
    private fun Editing.ok(): Editing {
        val again = Edits.apply(s, Edits.parse(Edits.format(edits)))
        assertEquals(segments, Edits.segments(again))
        assertEquals(day.legs, again.legs)
        assertTrue(segments.zipWithNext().all { (a, b) -> a.endMs == b.startMs })
        return this
    }
    private fun first(a: Activity, from: Int = 3) = e0.segments.withIndex().first { it.index >= from && it.value.activity == a && it.value.durationS > 60 }.index

    @Test
    fun manySmallStepsAreOneEdit() {
        val i = first(Activity.SKIING)
        var e = e0.pick(i)
        val o = e.span
        repeat(5) { e = e.moveEnd(e.span.endMs - 10_000).ok() }
        assertEquals(o.endMs - 50_000, e.span.endMs)
        e = e.moveStart(e.span.startMs - 10_000).ok().become(Activity.WALKING).ok()
        assertEquals(1, e.edits.size)
        assertEquals(Span(Activity.WALKING, o.startMs - 10_000, o.endMs - 50_000), e.span)
        assertEquals(e0.segments, e.undo().segments)
        assertTrue(e.undo().edits.isEmpty())
        // Moved back to where it was, there's nothing to save.
        assertTrue(e0.pick(i).moveEnd(o.endMs + 10_000).moveEnd(o.endMs).edits.isEmpty())
    }

    @Test
    fun becomingWhatsNextDoorJoinsAndCanBeMovedOn() {
        val i = e0.segments.indices.first { k -> k > 2 && e0.segments[k - 1].activity == Activity.LIFT && e0.segments[k].activity != Activity.SKIING && e0.segments[k].durationS > 30 }
        val lift = e0.segments[i - 1]
        var e = e0.pick(i).become(Activity.LIFT).ok()
        assertEquals(lift.startMs, e.span.startMs)
        assertEquals(s.liftCount, e.day.liftCount)
        // Changing your mind gives the neighbour back.
        assertEquals(lift, e.become(Activity.BREAK).ok().segments[i - 1])
        // Moving the start of what they became doesn't leave a scrap of a lift behind.
        e = e.moveStart(lift.startMs + 10_000).ok()
        assertEquals(s.liftCount, e.day.liftCount)
        assertEquals(lift.startMs + 10_000, e.span.startMs)
    }

    @Test
    fun splitJoinPickUndo() {
        val i = first(Activity.SKIING)
        var e = e0.pick(i).split().ok()
        assertEquals(i + 1, e.picked)
        assertEquals(s.runCount + 1, e.day.runCount)
        val cut = e.span.startMs
        e = e.moveStart(cut + 20_000).ok()
        assertEquals(cut + 20_000, e.segments[i].endMs)
        assertEquals(2, e.edits.size)
        e = e.pick(i).become(Activity.CLIMB).ok()
        assertEquals(LegType.CLIMB, e.day.legs.first { it.startMs >= e0.segments[i].startMs - 1 }.type)
        e = e.undo().undo().ok()
        assertEquals(s.runCount + 1, e.day.runCount)
        assertEquals(cut, e.segments[i].endMs)
        e = e.undo().ok()
        assertEquals(e0.segments, e.segments)
        assertTrue(e.undo().edits.isEmpty())
        e = e0.pick(i).join(next = true).ok()
        assertEquals(e0.segments[i + 1].endMs, e.span.endMs); assertEquals(i, e.picked); assertEquals(Activity.SKIING, e.span.activity)
        e = e.join(next = false).ok()
        assertEquals(e0.segments[i - 1].startMs, e.span.startMs); assertEquals(i - 1, e.picked)
        assertEquals(e0.segments, e.reset().segments)
    }

    @Test
    fun endsStopWhereTheyShould() {
        val a = e0.pick(0)
        assertFalse(a.startMoves); assertTrue(a.endMoves)
        assertEquals(a, a.moveStart(a.span.startMs + 60_000))
        assertEquals(a, a.join(next = false))
        val z = e0.pick(e0.segments.size - 1)
        assertFalse(z.endMoves)
        // Never shorter than 5 s, never past the end of the recording.
        val i = first(Activity.LIFT)
        val e = e0.pick(i).moveStart(Long.MAX_VALUE).ok()
        assertTrue(e.span.endMs - e.span.startMs in 4_000..7_000)
        val all = e0.pick(i).moveEnd(Long.MAX_VALUE).moveStart(0).ok()
        assertEquals(1, all.segments.size)
        assertEquals(e0.segments, all.undo().segments)
        assertEquals(e.segments, e.preview(e.span.startMs, e.span.endMs))
        val p = e0.pick(i)
        assertEquals(p.moveEnd(p.span.endMs + 30_000).segments, p.preview(p.span.startMs, p.endAt(p.span.endMs + 30_000)))
    }

    @Test
    fun trimAndAnEmptyDay() {
        val a = e0.segments[4].startMs; val b = e0.segments[30].endMs
        val e = e0.pick(10).trim(a, b, b + 1).ok()
        assertEquals(e0.segments[10], e.span)
        assertEquals(e0.segments, e.undo().segments)
        val none = Editing.of(SessionSummary.empty(), emptyList())
        assertTrue(none.segments.isEmpty()); none.pick(3); none.undo(); none.reset()
    }

    @Test
    fun aHundredRandomTaps() {
        val r = java.util.Random(3)
        repeat(6) {
            var e = e0
            repeat(100) {
                e = when (r.nextInt(9)) {
                    0, 1 -> e.pick(r.nextInt(e.segments.size))
                    2 -> e.become(Activity.entries[r.nextInt(7)])
                    3 -> e.moveStart(e.span.startMs + (r.nextGaussian() * 60_000).toLong())
                    4 -> e.moveEnd(e.span.endMs + (r.nextGaussian() * 60_000).toLong())
                    5 -> e.split()
                    6 -> e.join(r.nextBoolean())
                    7 -> e.undo()
                    else -> e.pickAt(s.startMs + (r.nextDouble() * (s.endMs - s.startMs)).toLong())
                }
                assertTrue(e.span.endMs > e.span.startMs)
            }
            e.ok()
            while (e.edits.isNotEmpty()) e = e.undo()
            assertEquals(e0.segments, e.segments)
        }
    }
}
