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

/** Setting any segment of a day by hand. */
class SegmentEditsTest {
    private val start = java.time.ZonedDateTime.of(2026, 12, 19, 9, 0, 0, 0, ZoneId.of("America/Denver")).toInstant().toEpochMilli()
    private val d = DemoData.generateDay(start, seed = 4)
    private val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps, d.motion)
    private val base = Edits.segments(s)

    private fun Edit.Mark?.on(x: SessionSummary = s) = Edits.apply(x, listOf(this!!)).also { check(it) }

    /** What must hold for any day after any edit. */
    private fun check(t: SessionSummary) {
        val sp = Edits.segments(t)
        assertTrue(sp.all { it.endMs > it.startMs })
        assertTrue(sp.zipWithNext().all { (a, b) -> a.endMs == b.startMs || t.pauses.any { it.first == a.endMs && it.last == b.startMs } }, "back to back")
        assertEquals(t.track.first().tMs, sp.first().startMs)
        assertEquals(t.track.last().tMs, sp.last().endMs)
        // The run and lift list, the totals and the time chart say the same.
        assertEquals(sp.count { it.activity == Activity.SKIING }, t.runCount)
        assertEquals(sp.count { it.activity == Activity.LIFT }, t.liftCount)
        assertTrue(t.legs.zipWithNext().all { (a, b) -> a.endMs <= b.startMs })
        val tot = Timeline.totals(Timeline.of(t))
        assertEquals(tot[Activity.SKIING]!!, t.runTimeS, 3.0 * t.runCount)
        assertEquals(s.track, t.track, "the recording is never changed")
        // Nothing downstream trips over it.
        Insights.highlights(t); Insights.runs(t); Insights.verticalByHour(t); Insights.speedHistogram(t); Gpx.write(t); Fatigue.of(t)
        Season.summarize("x", listOf(DayRecord("1", t))); RunQuery.fromDay(DayRecord("1", t))
    }

    @Test
    fun segmentsCoverTheDayWithoutSlivers() {
        check(s)
        assertEquals(Activity.entries.toSet() - Activity.CLIMB, base.map { it.activity }.toSet())
        assertTrue(base.none { it.endMs - it.startMs < 3000 && it.activity !in setOf(Activity.SKIING, Activity.LIFT, Activity.CLIMB) })
    }

    @Test
    fun everySegmentCanBecomeEveryState() {
        for (i in base.indices step 5) for (x in Activity.entries) {
            val m = Edits.change(base, i, base[i].startMs, base[i].endMs, x)
            if (x == base[i].activity) { assertEquals(null, m); continue }
            val t = m.on()
            val mid = (base[i].startMs + base[i].endMs) / 2
            assertEquals(x, Timeline.at(Timeline.of(t), mid))
            // Segments that aren't next to it stay exactly as they were.
            val after = Edits.segments(t)
            assertTrue(after.containsAll(base.filterIndexed { k, _ -> kotlin.math.abs(k - i) > 1 }))
            // Legs that weren't touched are the same to the last digit, queue apart.
            val same = t.legs.count { l -> s.legs.any { it.copy(waitS = 0.0) == l.copy(waitS = 0.0) } }
            assertTrue(same >= s.legs.size - 3, "$same of ${s.legs.size}")
        }
    }

    @Test
    fun movingAnEndMovesTheNeighbour() {
        val i = base.indexOf(base.filter { it.activity == Activity.SKIING }[3])
        val o = base[i]
        for (by in listOf(-40_000L, -5_000L, 5_000L, 40_000L)) {
            val later = Edits.segments(Edits.change(base, i, o.startMs, o.endMs + by, o.activity).on())
            val k = later.indexOfFirst { it.startMs == o.startMs }
            assertEquals(o.endMs + by, later[k].endMs)
            assertEquals(o.activity, later[k].activity)
            if (by < 0) assertEquals(base[i + 1].copy(startMs = o.endMs + by), later[k + 1])
            val earlier = Edits.segments(Edits.change(base, i, o.startMs + by, o.endMs, o.activity).on())
            val j = earlier.indexOfFirst { it.endMs == o.endMs }
            assertEquals(o.startMs + by, earlier[j].startMs)
            if (by > 0) assertEquals(base[i - 1].copy(endMs = o.startMs + by), earlier[j - 1])
        }
        // Far enough, it swallows what's in between whole.
        val far = Edits.segments(Edits.change(base, i, o.startMs, base[i + 3].startMs + 1000, o.activity).on())
        assertEquals(base.size - 2, far.size)
    }

    @Test
    fun aRunCutInTwoWithABreakBetween() {
        val i = base.indices.filter { base[it].activity == Activity.SKIING }.maxBy { base[it].durationS }
        val o = base[i]
        val third = (o.endMs - o.startMs) / 3 / 1000 * 1000
        val e = ArrayList<Edit>()
        e += Edits.split(base, i, o.startMs + third)
        var now = Edits.apply(s, e).also { check(it) }
        assertEquals(s.runCount + 1, now.runCount)
        e += Edits.split(Edits.segments(now), i + 1, o.startMs + 2 * third)
        now = Edits.apply(s, e)
        assertEquals(s.runCount + 2, now.runCount)
        val sp = Edits.segments(now)
        e += Edits.change(sp, i + 1, sp[i + 1].startMs, sp[i + 1].endMs, Activity.BREAK)!!
        now = Edits.apply(s, e).also { check(it) }
        assertEquals(s.runCount + 1, now.runCount)
        // Made skiing again it's one run, as before.
        val back = Edits.segments(now)
        e += Edits.change(back, i + 1, back[i + 1].startMs, back[i + 1].endMs, Activity.SKIING)!!
        now = Edits.apply(s, e).also { check(it) }
        assertEquals(base, Edits.segments(now))
        assertEquals(s.totalVerticalM, now.totalVerticalM, 1e-6)
        assertEquals(e, Edits.parse(Edits.format(e)))
        // Edits on top of an edited day are the same as all of them on the recording.
        assertEquals(now, e.fold(s) { x, one -> Edits.apply(x, listOf(one)) })
    }

    @Test
    fun liftLineFollowsTheEdit() {
        val i = base.indices.first { it > 5 && base[it].activity == Activity.LIFT_LINE && base[it].durationS > 60 && base[it + 1].activity == Activity.LIFT }
        val lift = base[i + 1]
        fun wait(t: SessionSummary) = t.lifts.first { it.endMs >= lift.endMs - 2000 }.waitS
        val longer = Edits.change(base, i, base[i].startMs, base[i].endMs + 20_000, Activity.LIFT_LINE).on()
        assertEquals(wait(s) + 20, wait(longer), 2.0)
        val none = Edits.change(base, i, base[i].startMs, base[i].endMs, Activity.STANDING).on()
        assertEquals(0.0, wait(none))
        val part = Edits.change(base, i, base[i].endMs - 30_000, base[i].endMs, Activity.LIFT_LINE).on()
        assertEquals(30.0, wait(part), 2.0)
        assertEquals(s.liftWaitS - wait(s) + wait(part), part.liftWaitS, 1.0)
    }

    @Test
    fun jumpsCountWhereYouSayYouSkied() {
        val air = s.legs.first { it.jumps.isNotEmpty() }
        val i = base.indexOfFirst { it.activity == Activity.SKIING && air.startMs >= it.startMs - 1000 && air.endMs <= it.endMs + 1000 }
        val not = Edits.change(base, i, base[i].startMs, base[i].endMs, Activity.WALKING)!!
        assertEquals(s.jumpCount - air.jumps.size, not.on().jumpCount)
        val sp = Edits.segments(not.on())
        val k = sp.indexOfFirst { it.activity == Activity.WALKING && it.startMs <= base[i].startMs && it.endMs >= base[i].endMs }
        assertEquals(s.jumpCount, Edits.apply(not.on(), listOf(Edits.change(sp, k, sp[k].startMs, sp[k].endMs, Activity.SKIING)!!)).jumpCount)
    }

    @Test
    fun aDayRecordedInTwoGoes() {
        val gap = base.indices.first { it > 20 && base[it].activity == Activity.LIFT_LINE }
        val a = base[gap].startMs + 10_000; val b = a + 600_000
        fun part(from: Long, to: Long) = SkiAnalyzer.analyze(d.gps.filter { it.tMs in from..to }, d.baro.filter { it.tMs in from..to }, d.jumps.filter { it.takeoffMs in from..to })
        val first = part(0, a)
        val two = SessionSummary.join(listOf(first, part(b, Long.MAX_VALUE)))
        val sp = Edits.segments(two)
        val last = sp.indexOfLast { it.endMs <= a }
        assertEquals(sp.first().startMs..sp[last].endMs, Edits.reach(sp, 1))
        assertEquals(sp[last + 1].startMs..sp.last().endMs, Edits.reach(sp, last + 1))
        fun holds(t: SessionSummary) {
            val x = Edits.segments(t)
            assertTrue(x.none { it.startMs < two.pauses[0].last && it.endMs > two.pauses[0].first }, "nothing over the stop")
            assertEquals(Edits.segments(two).sumOf { it.durationS }, x.sumOf { it.durationS }, 0.01)
        }
        // Even an edit that says so doesn't reach over the stop.
        holds(Edits.apply(two, listOf(Edit.Mark(a - 60_000, b + 60_000, Activity.BREAK))))
        // Made at lunch, before the second go: the same edit still holds after it.
        val i = Edits.segments(first).indexOfFirst { it.activity == Activity.SKIING }
        val m = Edits.segments(first).let { Edits.change(it, i, it[i].startMs, it[i].endMs, Activity.LIFT)!! }
        val t = Edits.apply(two, listOf(m)); holds(t)
        assertEquals(two.runCount - 1, t.runCount)
    }

    @Test
    fun trimAndOldFixesMixWithNewOnes() {
        val i = base.indexOfFirst { it.activity == Activity.SKIING }
        val m = Edits.change(base, i, base[i].startMs, base[i].endMs, Activity.LIFT)!!
        val a = base[i].startMs - 20_000; val b = base[40].endMs - 5_000
        for (e in listOf(listOf(Edit.Trim(a, b, start + 86_400_000), m), listOf(m, Edit.Trim(a, b, start + 86_400_000)))) {
            val t = Edits.apply(s, e)
            val sp = Edits.segments(t)
            assertTrue(sp.first().startMs >= a && sp.last().endMs <= b)
            assertTrue(sp.zipWithNext().all { (x, y) -> x.endMs == y.startMs })
            assertTrue(t.legs.all { it.startMs >= a && it.endMs <= b })
            assertEquals(LegType.LIFT, t.legs.first { it.endMs > base[i].startMs + 5000 }.type)
        }
        // A day fixed up with 0.20 reads the same, and can be edited further.
        val run = s.runs[2]
        val old = listOf(Edit.Split(Edits.at(run)), Edit.Retype(Edits.at(run) + 30_000, LegType.LIFT))
        val before = Edits.apply(s, old)
        val sp = Edits.segments(before)
        val k = sp.indexOfLast { it.activity == Activity.SKIING }
        val after = Edits.apply(s, old + Edits.change(sp, k, sp[k].startMs, sp[k].endMs, Activity.CLIMB)!!)
        assertEquals(before.runCount - 1, after.runCount)
        assertEquals(before.liftCount, after.liftCount)
        // The other way round works too.
        val mixed = Edits.apply(s, listOf(m) + old)
        assertEquals(s.liftCount + 2 - (if (base[i - 1].activity == Activity.LIFT) 1 else 0), mixed.liftCount)
    }

    @Test
    fun randomEditsNeverBreakTheDay() {
        val r = java.util.Random(7)
        repeat(12) {
            val e = ArrayList<Edit>()
            var t = s
            repeat(25) {
                val sp = Edits.segments(t)
                val i = r.nextInt(sp.size)
                val reach = Edits.reach(sp, i)
                val m = if (r.nextInt(4) == 0 && sp[i].durationS > 10) Edits.split(sp, i, (sp[i].startMs + sp[i].endMs) / 2)
                else Edits.change(sp, i,
                    (sp[i].startMs + (r.nextGaussian() * 60_000).toLong()).coerceIn(reach.first, sp[i].endMs - 5000L.coerceAtMost(sp[i].endMs - sp[i].startMs)),
                    (sp[i].endMs + (r.nextGaussian() * 60_000).toLong()).coerceIn(sp[i].endMs, reach.last),
                    if (r.nextBoolean()) sp[i].activity else Activity.entries[r.nextInt(7)])
                if (m != null) { e += m; t = Edits.apply(t, listOf(m)); val x = Edits.segments(t); assertTrue(x.zipWithNext().all { (a, b) -> a.endMs == b.startMs }) }
            }
            assertEquals(Edits.segments(t), Edits.segments(Edits.apply(s, Edits.parse(Edits.format(e)))))
            assertEquals(base.first().startMs, Edits.segments(t).first().startMs); assertEquals(base.last().endMs, Edits.segments(t).last().endMs)
        }
    }

    @Test
    fun anEditIsQuickOnABigDay() {
        val t0 = 1_766_000_000_000L
        val gps = List(8 * 3600 * 5) { i -> GpsFix(t0 + i * 200L, 39.6 + (i % 9000) * 1e-6, -105.9, 3000 - 300 * kotlin.math.abs((i % 9000) / 4500.0 - 1), 8.0, 5.0, 8.0) }
        val big = SkiAnalyzer.analyze(gps)
        var t = Edits.apply(big, listOf(Edit.Mark(t0 + 1_000_000, t0 + 1_200_000, Activity.BREAK)))
        val a = System.nanoTime()
        repeat(10) { t = Edits.apply(t, listOf(Edit.Mark(t0 + 2_000_000 + it * 1000, t0 + 2_200_000, Activity.SKIING))) }
        println("COST one edit: ${(System.nanoTime() - a) / 1e7} ms")
        assertTrue((System.nanoTime() - a) / 1e7 < 200)
    }
}
