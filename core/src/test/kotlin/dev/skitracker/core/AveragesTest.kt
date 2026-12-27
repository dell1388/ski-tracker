package dev.skitracker.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AveragesTest {
    private val run = PisteKind.RUN
    private val lift = PisteKind.LIFT

    /** Builds a day out of stretches in a straight line, one point a second (or every [stepMs]). */
    private class Day(val start: Long, val stepMs: Long = 1000) {
        var t = start; var lat = 39.6; var alt = 3500.0
        val track = arrayListOf(TrackPoint(t, lat, -105.9, alt, 0.0))
        val legs = ArrayList<Leg>(); val trails = ArrayList<LegTrails?>(); val pauses = ArrayList<LongRange>()
        private val segs = ArrayList<TrailSegment>()

        fun go(seconds: Int, mps: Double, down: Double, on: String? = null): Day {
            val from = t
            repeat((seconds * 1000 / stepMs).toInt()) {
                val dt = stepMs / 1000.0
                t += stepMs; lat -= mps * dt / 111_194.93; alt -= down * dt
                track += TrackPoint(t, lat, -105.9, alt, mps)
            }
            if (on != null) segs += TrailSegment(on, "easy", from, t)
            return this
        }
        /** No signal for a while. */
        fun hole(seconds: Int, mps: Double, down: Double): Day {
            t += seconds * 1000; lat -= mps * seconds / 111_194.93; alt -= down * seconds
            track += TrackPoint(t, lat, -105.9, alt, mps)
            return this
        }
        fun leg(type: LegType, waitS: Double = 0.0, what: Day.() -> Unit): Day {
            val from = t; segs.clear(); what()
            legs += SkiAnalyzer.legFrom(track, type, from, t, emptyList(), waitS)!!
            trails += segs.toList().takeIf { it.isNotEmpty() }?.let { LegTrails(it, 1.0) }
            return this
        }
        private fun at(altM: Double) { t += 60_000; alt = altM; track += TrackPoint(t, lat, -105.9, alt, 0.0) }
        /** From the same top each time, or [fromM] below it. */
        fun run(fromM: Double = 0.0, what: Day.() -> Unit): Day { at(3500.0 - fromM); return leg(LegType.RUN, 0.0, what) }
        fun lift(waitS: Double = 0.0, what: Day.() -> Unit): Day { at(3000.0); return leg(LegType.LIFT, waitS, what) }
        fun done(area: String? = "A") = DayRecord("$start", SessionSummary(start, t, legs, track, AltitudeSource.GPS, pauses = pauses), trails, area)
    }

    private fun List<PlaceAverage>.at(name: String) = single { it.name == name }
    private fun near(want: Double, got: Double, tol: Double = 0.02) = assertTrue(Math.abs(want - got) <= want * tol + 1e-9, "wanted $want, got $got")

    @Test fun averagesTimesAndSpeedsOverRunsAndDays() {
        val a = Day(1_000_000).run { go(100, 10.0, 2.0, "Bear Paw") }.lift { go(300, 3.0, -1.0, "Chair") }
            .run { go(200, 5.0, 1.0, "Bear Paw") }.lift(120.0) { go(200, 4.5, -1.5, "Chair") }.done()
        val b = Day(100_000_000).run { go(60, 10.0, 200 / 60.0, "bear paw ") }.done()
        val all = Averages.of(listOf(b, a))
        val t = all.at("bear paw") // the newest spelling
        assertEquals(3, t.count); assertEquals(3, t.usual.size)
        near(120.0, t.avgTimeS)
        near(2600.0 / 360, t.avgSpeedMps) // metres over seconds, not the middle of the speeds
        near(60.0, t.quickest.pass.timeS); assertEquals(b.id, t.quickest.day.id)
        assertEquals(listOf(1, 2, 1), t.passes.map { it.pass.no })
        val c = all.at("Chair")
        assertEquals(lift, c.kind); near(250.0, c.avgTimeS); near(1800.0 / 500, c.avgSpeedMps)
        assertEquals(120.0, c.avgWaitS) // the first ride had none
        assertNull(t.avgWaitS)
    }

    @Test fun aRunIsSharedOutToTheTrailsItWentAlong() {
        val d = Day(0).run { go(100, 10.0, 2.0, "Top"); go(50, 8.0, 2.0, "Bottom") }.run(200.0) { go(40, 8.0, 2.5, "Bottom") }.done()
        val all = Averages.ofDay(d)
        near(100.0, all.at("Top").avgTimeS); near(45.0, all.at("Bottom").avgTimeS); near(8.0, all.at("Bottom").avgSpeedMps)
    }

    @Test fun stopsOnATrailDontCount() {
        val d = Day(0).run { go(60, 10.0, 2.0, "T"); go(1200, 0.0, 0.0, "T"); go(60, 10.0, 2.0, "T") }.done()
        val t = Averages.ofDay(d).at("T")
        assertEquals(1, t.count); near(120.0, t.avgTimeS, 0.03); near(10.0, t.avgSpeedMps, 0.03)
    }

    @Test fun aStoppedLiftIsALongerRide() {
        val d = Day(0).lift { go(100, 3.0, -1.0, "L"); go(200, 0.0, 0.0, "L"); go(100, 3.0, -1.0, "L") }.done()
        val l = Averages.ofDay(d).at("L")
        near(400.0, l.avgTimeS); near(3.0, l.avgSpeedMps, 0.03)
    }

    @Test fun partOfATrailCountsForSpeedNotTime() {
        val d = Day(0).run { go(100, 10.0, 2.0, "T") }.run { go(50, 6.0, 2.0, "T") }.run { go(90, 10.0, 2.0, "T") }
            .run { go(15, 10.0, 2.0, "T") }.done()
        val t = Averages.ofDay(d).at("T")
        assertEquals(3, t.count, "the last one only clipped it"); assertEquals(2, t.usual.size)
        near(95.0, t.avgTimeS); near(2200.0 / 240, t.avgSpeedMps)
    }

    @Test fun theTimeIsForTheStretchYouDoMost() {
        // All the way once, the lower half three times, the upper half twice.
        val d = Day(0).run { go(100, 10.0, 3.0, "T") }
            .run(150.0) { go(40, 10.0, 3.6, "T") }.run(150.0) { go(50, 10.0, 3.0, "T") }.run(140.0) { go(60, 8.0, 2.6, "T") }
            .run { go(50, 10.0, 3.0, "T") }.run { go(50, 10.0, 3.0, "T") }.done()
        val t = Averages.ofDay(d).at("T")
        assertEquals(6, t.count); assertEquals(listOf(2, 3, 4), t.usual.map { it.pass.no }); near(50.0, t.avgTimeS)
        near(3380.0 / 350, t.avgSpeedMps)
    }

    @Test fun altitudeThatIsOffByAFewMetresIsTheSameTrail() {
        val a = Day(0).run { go(100, 10.0, 1.0, "T") }.done(); val b = Day(90_000_000).run(18.0) { go(90, 10.0, 1.0, "T") }.done()
        assertEquals(2, Averages.of(listOf(a, b)).at("T").usual.size)
    }

    @Test fun crossingsBreakNothingAndMakeNothing() {
        // Off the trail for 8 s where another crosses, and into the trees for a minute.
        val d = Day(0).run { go(60, 10.0, 2.0, "T"); go(8, 10.0, 2.0, "X"); go(60, 10.0, 2.0, "T"); go(60, 5.0, 2.0); go(40, 10.0, 2.0, "T") }.done()
        val all = Averages.ofDay(d)
        assertEquals(listOf("T"), all.map { it.name })
        assertEquals(1, all[0].count); near(168.0, all[0].avgTimeS)
    }

    @Test fun flatTrailsGoByDistance() {
        val d = Day(0).run { go(100, 6.0, 0.1, "Flat"); go(40, 10.0, 2.0) }.run { go(45, 6.0, 0.2, "Flat"); go(40, 10.0, 2.0) }.done()
        val f = Averages.ofDay(d).at("Flat")
        assertEquals(2, f.count); assertEquals(1, f.usual.size); near(100.0, f.avgTimeS)
    }

    @Test fun noSignalForAWhile() {
        val d = Day(0).run { go(60, 10.0, 2.0); hole(40, 10.0, 2.0); go(50, 10.0, 2.0) }.done().let { d ->
            d.copy(trails = listOf(LegTrails(listOf(TrailSegment("T", null, d.summary.startMs, d.summary.endMs)), 1.0)))
        }
        val t = Averages.ofDay(d).at("T")
        near(150.0, t.avgTimeS); near(10.0, t.avgSpeedMps)
    }

    @Test fun liftsThatStartSideBySide() {
        // The first seconds look like the neighbour; the ride is still the whole ride, and only one.
        val d = Day(0).lift(60.0) { go(20, 3.0, -1.0, "Other"); go(280, 3.0, -1.0, "Mine") }.done()
        val all = Averages.ofDay(d)
        assertEquals(listOf("Mine"), all.map { it.name }); near(300.0, all[0].avgTimeS); assertEquals(60.0, all[0].avgWaitS)
    }

    @Test fun theCountsAddUpToTheDaysLifts() {
        // A short one, one the map doesn't have, one it has no name for, and one got off early.
        val d = Day(0).lift { go(300, 3.0, -1.0, "Mine") }.lift { go(30, 3.0, -1.0, "Mine") }.lift { go(200, 3.0, -1.0) }
            .lift { go(100, 1.0, -0.3, "Unnamed magic carpet lift") }.lift { go(60, 3.0, -1.0, "Mine") }.done()
        val all = Averages.ofDay(d)
        assertEquals(mapOf("Mine" to 3, Averages.UNMAPPED to 1, "Unnamed magic carpet lift" to 1), all.associate { it.name to it.count })
        near(300.0, all.at("Mine").avgTimeS)
        assertEquals(all.map { it.name to it.count }, Averages.of(listOf(d)).map { it.name to it.count }, "a day without a run is in the season too")
        val next = Day(90_000_000).run { go(100, 10.0, 2.0, "T") }.lift { go(300, 3.0, -1.0, "Mine") }.done()
        assertEquals(4, Averages.of(listOf(d, next)).at("Mine").count)
    }

    @Test fun aDriveJoinedToTheFirstLiftIsNotTheLift() {
        val d = Day(0).lift { go(600, 12.0, -0.2); go(300, 3.0, -1.0, "L") }.done()
        near(300.0, Averages.ofDay(d).at("L").avgTimeS)
    }

    @Test fun sameNameAtAnotherResortIsAnotherTrail() {
        val a = Day(0).run { go(100, 10.0, 2.0, "Main Street") }.done("A")
        val b = Day(90_000_000).run { go(200, 10.0, 2.0, "Main Street") }.done("B")
        assertEquals(setOf("A" to 1, "B" to 1), Averages.of(listOf(a, b)).map { it.area to it.count }.toSet())
    }

    @Test fun unnamedAndUnmatchedAreLeftOut() {
        assertTrue(Averages.ofDay(Day(0).run { go(100, 10.0, 2.0, "Unnamed easy run") }.run { go(90, 9.0, 2.0) }.done()).isEmpty())
        assertTrue(Averages.ofDay(DayRecord("1", SessionSummary.empty(1))).isEmpty())
        assertTrue(Averages.of(emptyList()).isEmpty())
    }

    @Test fun rateOfThePhoneMakesNoDifference() {
        fun d(step: Long) = Averages.ofDay(Day(0, step).run { go(100, 10.0, 2.0, "T"); go(30, 0.0, 0.0, "T"); go(50, 6.0, 2.0, "T") }.done()).at("T")
        near(d(1000).avgTimeS, d(200).avgTimeS); near(d(1000).avgSpeedMps, d(200).avgSpeedMps)
    }

    @Test fun sorting() {
        val d = Day(0).run { go(100, 10.0, 2.0, "Slow one") }.run { go(50, 15.0, 2.0, "Quick") }.run { go(50, 15.0, 2.0, "Quick") }.run { go(80, 12.0, 2.0, "aa") }.done()
        val all = Averages.ofDay(d)
        fun names(by: PlaceSort, rev: Boolean = false) = Averages.sort(all, by, rev).map { it.name }
        assertEquals(listOf("Quick", "aa", "Slow one"), names(PlaceSort.COUNT))
        assertEquals(listOf("Quick", "aa", "Slow one"), names(PlaceSort.TIME))
        assertEquals(listOf("Slow one", "aa", "Quick"), names(PlaceSort.SPEED, true))
        assertEquals(listOf("aa", "Quick", "Slow one"), names(PlaceSort.NAME))
    }

    private val demo = DemoData.season(5, 1_766_757_600_000L).map { d ->
        val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps)
        DayRecord("${d.startMs}", s, TrailMatcher.match(s, Overpass.parse(d.pistesJson)), "Keystone")
    }

    @Test fun demoSeasonAddsUp() {
        val all = Averages.of(demo)
        val lifts = all.filter { it.kind == lift }; val trails = all.filter { it.kind == run }
        assertTrue(trails.size > 10 && lifts.size > 3, "${trails.size} trails, ${lifts.size} lifts")
        // Every ride is on one lift, so the rides add up to the days' own count.
        assertEquals(demo.sumOf { it.summary.liftCount }, lifts.sumOf { it.count })
        for (l in lifts) { assertTrue(l.avgTimeS in 60.0..1500.0, "${l.name} ${l.avgTimeS}"); assertTrue(l.avgSpeedMps in 1.0..8.0, "${l.name} ${l.avgSpeedMps}") }
        for (p in demo.flatMap { Averages.passes(it) }.filter { it.kind == run }) {
            val leg = demo.first { d -> p.startMs in d.summary.startMs..d.summary.endMs }.summary.runs[p.no - 1]
            assertTrue(p.timeS <= leg.durationS + 1 && p.topSpeedMps <= leg.maxSpeedMps && p.distanceM <= leg.distanceM + 1, "$p in $leg")
        }
    }

    @Test fun digestsGiveTheSame() {
        val f = File.createTempFile("avg", "")
        try {
            val slim = demo.map { DayDigest.write(f, "k", it); assertNotNull(DayDigest.read(f, it.id, "k") { error("not needed") }) }
            fun List<DayRecord>.all() = Averages.of(this).map { p -> listOf(p.kind, p.name, p.detail, p.area, p.avgTimeS, p.avgSpeedMps, p.avgWaitS, p.passes.map { it.pass }, p.usual.size) }
            assertEquals(demo.all(), slim.all())
            assertEquals(demo.all(), demo.map { DayDigest.of(it) }.all())
        } finally { f.delete() }
    }

    @Test fun editsCarryOver() {
        val d = demo[0]; val s = d.summary
        val ride = s.lifts[2]
        // Turning a ride into something else takes it out of the averages.
        val e = Edits.apply(s, listOf(Edit.Mark(ride.startMs, ride.endMs, Activity.WALKING)))
        val pistes = Overpass.parse(DemoData.season(5, 1_766_757_600_000L)[0].pistesJson)
        val before = Averages.passes(d).count { it.kind == lift }
        val after = Averages.passes(DayRecord(d.id, e, TrailMatcher.match(e, pistes), d.area))
        assertEquals(e.liftCount, after.count { it.kind == lift })
        assertEquals(before - 1, after.count { it.kind == lift }); assertTrue(after.none { it.kind == lift && it.startMs == ride.startMs })
    }
}
