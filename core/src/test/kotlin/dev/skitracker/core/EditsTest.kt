package dev.skitracker.core

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EditsTest {
    private val start = java.time.ZonedDateTime.of(2026, 12, 19, 9, 0, 0, 0, ZoneId.of("America/Denver")).toInstant().toEpochMilli()
    private val d = DemoData.generateDay(start, seed = 4)
    private val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps)

    @Test
    fun roundTrip() {
        val e = listOf(Edit.Trim(1, 2), Edit.Split(3), Edit.Merge(4), Edit.Retype(5, LegType.LIFT))
        assertEquals(e, Edits.parse(Edits.format(e)))
    }

    @Test
    fun splitMergeRetype() {
        val run = s.runs[2]
        val i = s.legs.indexOf(run)
        val split = Edits.apply(s, listOf(Edit.Split(Edits.at(run))))
        assertEquals(s.legs.size + 1, split.legs.size)
        assertEquals(LegType.RUN, split.legs[i + 1].type)
        assertEquals(run.verticalM, split.legs[i].verticalM + split.legs[i + 1].verticalM, 15.0)

        val merged = Edits.apply(split, listOf(Edit.Merge(Edits.at(split.legs[i]))))
        assertEquals(s.legs.size, merged.legs.size)
        assertEquals(run.verticalM, merged.legs[i].verticalM, 15.0)

        val retyped = Edits.apply(s, listOf(Edit.Retype(Edits.at(run), LegType.LIFT)))
        assertEquals(s.runCount - 1, retyped.runCount)
        assertEquals(LegType.LIFT, retyped.legs[i].type)
    }

    @Test
    fun trimCutsTrackAndLegs() {
        val a = s.legs[3].startMs
        val b = s.legs[10].endMs - 60_000
        val t = Edits.apply(s, listOf(Edit.Trim(a, b)))
        assertTrue(t.track.all { it.tMs in a..b })
        assertTrue(t.legs.all { it.startMs >= a && it.endMs <= b })
        assertEquals(8, t.legs.size)
    }

    @Test
    fun editsChainInOrder() {
        val run = s.runs[1]
        val t = Edits.apply(s, listOf(Edit.Split(Edits.at(run)), Edit.Retype(Edits.at(run) + 30_000, LegType.LIFT)))
        assertEquals(s.runCount, t.runCount)
        assertEquals(s.liftCount + 1, t.liftCount)
    }
}
