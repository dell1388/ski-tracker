package dev.skitracker.core

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DemoAndInsightsTest {
    private val start = java.time.ZonedDateTime.of(2026, 12, 19, 9, 0, 0, 0, ZoneId.of("America/Denver")).toInstant().toEpochMilli()
    private val day = DemoData.generateDay(start, seed = 3)
    private val s = SkiAnalyzer.analyze(day.gps, day.baro, day.jumps)

    @Test
    fun demoDayLooksLikeASkiDay() {
        assertTrue(day.gps.size in 6 * 3600..9 * 3600, "about a 7 h day, got ${day.gps.size} s")
        assertTrue(s.runCount in 8..40, "runs ${s.runCount}")
        assertTrue(s.liftCount >= s.runCount - 1, "lifts ${s.liftCount} vs runs ${s.runCount}")
        assertTrue(s.totalVerticalM > 4000, "vertical ${s.totalVerticalM}")
        assertTrue(s.topSpeedMps in 12.0..28.0, "top ${s.topSpeedMps}")
        assertTrue(s.skiingFraction in 0.1..0.6, "skiing share ${s.skiingFraction}")
        assertTrue(s.liftWaitS > 0)
    }

    @Test
    fun demoTrailsMatch() {
        val pistes = Overpass.parse(day.pistesJson)
        assertTrue(pistes.count { it.kind == PisteKind.LIFT } >= 10, "lifts")
        assertTrue(pistes.count { it.kind == PisteKind.RUN } >= 100, "trails")
        val m = TrailMatcher.match(s, pistes)
        val runNames = s.legs.indices.filter { s.legs[it].type == LegType.RUN }.mapNotNull { m[it]?.primary?.name }
        assertTrue(runNames.size >= s.runCount * 0.8, "matched ${runNames.size} of ${s.runCount} runs")
        val liftNames = s.legs.indices.filter { s.legs[it].type == LegType.LIFT }.mapNotNull { m[it]?.label }
        assertTrue(DemoData.startLiftName in liftNames, "start lift ${DemoData.startLiftName} in $liftNames")
        println("DEMO lifts ridden: ${liftNames.toSet()}")
        println("DEMO runs: ${runNames.size}/${s.runCount} matched, trails: ${runNames.toSet()}")
    }

    @Test
    fun keystoneMountain() {
        println("DEMO start ${DemoData.startLiftName}, usable ${DemoData.liftNames}, routes ${DemoData.routeCount}")
        assertTrue(DemoData.liftNames.size >= 5, "usable lifts ${DemoData.liftNames}")
        assertTrue(DemoData.routeCount >= 20, "routes ${DemoData.routeCount}")
        // Every fix sits on the real mountain: inside the map box and between base and summit.
        val alts = day.gps.map { it.altM }
        assertTrue(day.gps.all { it.lat in 39.55..39.63 && it.lon in -106.0..-105.88 })
        assertTrue(alts.min() > 2780 && alts.max() < 3830, "alt ${alts.min()}..${alts.max()}")
        println("DEMO day: ${s.runCount} runs, ${s.liftCount} lifts, vertical ${s.totalVerticalM.toInt()} m, top ${"%.1f".format(s.topSpeedMps)} m/s, alt ${alts.min().toInt()}..${alts.max().toInt()}")
    }

    @Test
    fun demoIsDeterministic() {
        val again = DemoData.generateDay(start, seed = 3)
        assertEquals(day.gps.size, again.gps.size)
        assertEquals(day.gps.last(), again.gps.last())
    }

    @Test
    fun seasonOfDemoDays() {
        val days = DemoData.season(4, start)
        assertEquals(4, days.size)
        assertTrue(days.zipWithNext().all { (a, b) -> b.startMs - a.startMs == 4 * 86_400_000L })
        val recs = days.map { d ->
            val ss = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps)
            DayRecord(d.startMs.toString(), ss, TrailMatcher.match(ss, Overpass.parse(d.pistesJson)))
        }
        val season = Season.summarize("demo", recs)
        assertTrue(season.trails.isNotEmpty() && season.trails.first().count >= 3, "trail history")
    }

    @Test
    fun insights() {
        val runs = Insights.runs(s)
        assertEquals(s.runCount, runs.size)
        for (r in runs) {
            assertTrue(r.avgPitchDeg in 1.0..40.0, "avg pitch ${r.avgPitchDeg}")
            assertTrue(r.steepestPitchDeg >= r.avgPitchDeg * 0.8, "steepest ${r.steepestPitchDeg} vs avg ${r.avgPitchDeg}")
        }
        val hist = Insights.speedHistogram(s)
        val histS = hist.sumOf { it.y }
        assertTrue(histS > s.runMovingS * 0.8 && histS <= s.runTimeS + 5, "histogram $histS vs moving ${s.runMovingS}")
        val byHour = Insights.verticalByHour(s, ZoneId.of("America/Denver"))
        assertEquals(9, byHour.first().x.toInt())
        assertTrue(kotlin.math.abs(byHour.sumOf { it.y } - s.totalVerticalM) < s.totalVerticalM * 0.15)
        assertTrue(Insights.highlights(s, runs, ZoneId.of("America/Denver")).any { it.startsWith("Fastest") })
        val (alt, spd) = Insights.runProfile(s, s.runs.first())
        assertTrue(alt.first().y > alt.last().y && spd.size == alt.size)
        assertTrue(Insights.speedSeries(s, 500).size in 400..1000)
    }

    @Test
    fun steepestOnAKnownSlope() {
        // 100 m flat, then 100 m at 30°.
        val pts = (0..200).map { i ->
            val d = i.toDouble()
            val alt = if (d <= 100) 1000.0 else 1000.0 - (d - 100) * kotlin.math.tan(Math.toRadians(30.0))
            TrackPoint(i * 1000L, 46.0 + d / 111_320.0, 7.0, alt, 10.0)
        }
        assertEquals(30.0, Insights.steepest(pts), 1.0)
    }
}

class ThinTest {
    @Test
    fun keepsPeaksAndValleys() {
        // A sawtooth with sharp one-sample peaks that plain every-Nth sampling would miss.
        val v = (0 until 10_000).map { i -> if (i % 137 == 68) 100.0 else if (i % 137 == 0) -100.0 else (i % 7).toDouble() }
        val t = Insights.thin(v, 400) { it }
        assertTrue(t.size <= 410, "size ${t.size}")
        assertEquals(100.0, t.max())
        assertEquals(-100.0, t.min())
        assertEquals(v.first(), t.first()); assertEquals(v.last(), t.last())
    }

    @Test
    fun legTrackReachesTheLegEnds() {
        val start = java.time.ZonedDateTime.of(2026, 12, 19, 9, 0, 0, 0, ZoneId.of("America/Denver")).toInstant().toEpochMilli()
        val d = DemoData.generateDay(start, seed = 5)
        val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps)
        for (leg in s.legs) {
            val pts = Insights.legTrack(s, leg)
            assertTrue(pts.size >= 2)
            assertTrue(pts.first().tMs - leg.startMs in 0..1500 && leg.endMs - pts.last().tMs in 0..1500)
            val full = s.track.filter { it.tMs in leg.startMs..leg.endMs }
            assertEquals(full.maxOf { it.altM }, pts.maxOf { it.altM })
            assertEquals(full.minOf { it.altM }, pts.minOf { it.altM })
        }
    }
}
