package dev.skitracker.core

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RunQueryTest {
    private val start = java.time.ZonedDateTime.of(2026, 12, 19, 9, 0, 0, 0, ZoneId.of("America/Denver")).toInstant().toEpochMilli()
    private val days = DemoData.season(3, start).mapIndexed { i, d ->
        val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps)
        DayRecord("d$i", s, TrailMatcher.match(s, Overpass.parse(d.pistesJson)), Overpass.areaName(d.pistesJson))
    }
    private val runs = days.flatMap { RunQuery.fromDay(it, it.area) }

    @Test
    fun itemsCarryTrailGradeAndArea() {
        assertEquals(days.sumOf { it.summary.runCount }, runs.size)
        assertTrue(runs.all { it.area == "Keystone" })
        assertTrue(runs.count { it.trail != null } >= runs.size * 0.8)
        assertTrue(runs.map { it.grade }.toSet().size >= 2, "grades ${runs.map { it.grade }.toSet()}")
        assertTrue(runs.all { it.steepestDeg > 0 })
    }

    @Test
    fun sortsBothWays() {
        val top = RunQuery.apply(runs, RunFilter(), RunSort.TOP)
        assertTrue(top.zipWithNext().all { (a, b) -> a.leg.maxSpeedMps >= b.leg.maxSpeedMps })
        val slowFirst = RunQuery.apply(runs, RunFilter(), RunSort.TOP, reversed = true)
        assertEquals(top.reversed().map { it.leg.maxSpeedMps }, slowFirst.map { it.leg.maxSpeedMps })
        val quick = RunQuery.apply(runs, RunFilter(), RunSort.DURATION)
        assertTrue(quick.zipWithNext().all { (a, b) -> a.leg.durationS <= b.leg.durationS })
        val chrono = RunQuery.apply(runs, RunFilter(), RunSort.TIME)
        assertTrue(chrono.zipWithNext().all { (a, b) -> a.leg.startMs <= b.leg.startMs })
    }

    @Test
    fun filters() {
        val g = runs.first { it.grade != Grade.UNRATED }.grade
        assertTrue(RunQuery.apply(runs, RunFilter(grades = setOf(g)), RunSort.TIME).all { it.grade == g })
        val name = runs.first { it.trailLabel != null }.trailLabel!!.split(" → ").first()
        val byName = RunQuery.apply(runs, RunFilter(text = name.lowercase().take(5)), RunSort.TIME)
        assertTrue(byName.isNotEmpty() && byName.all { it.trailLabel!!.lowercase().contains(name.lowercase().take(5)) })
        assertTrue(RunQuery.apply(runs, RunFilter(jumpsOnly = true), RunSort.TIME).all { it.leg.jumps.isNotEmpty() })
        assertTrue(RunQuery.apply(runs, RunFilter(areas = setOf("Nowhere")), RunSort.TIME).isEmpty())
        val now = days.last().summary.endMs
        val recent = RunQuery.apply(runs, RunFilter(sinceMs = 86_400_000L), RunSort.TIME, nowMs = now)
        assertEquals(RunQuery.fromDay(days.last()).size, recent.size)
    }

    @Test
    fun trailBests() {
        val bests = RunQuery.trailBests(runs)
        assertTrue(bests.isNotEmpty())
        for ((_, rs) in runs.filter { it.trailKey != null }.groupBy { it.trailKey }) {
            if (rs.size < 2) continue
            assertEquals(1, rs.count { TrailBest.FASTEST in bests[it].orEmpty() })
            assertEquals(1, rs.count { TrailBest.QUICKEST in bests[it].orEmpty() })
        }
        val only = RunQuery.apply(runs, RunFilter(bestsOnly = true), RunSort.TIME, bests = bests)
        assertEquals(bests.size, only.size)
    }

    @Test
    fun areaNameFromLanduse() {
        val json = """{"elements":[{"type":"way","id":1,"tags":{"landuse":"winter_sports","name":"Arapahoe Basin"}}]}"""
        assertEquals("Arapahoe Basin", Overpass.areaName(json))
        assertEquals(null, Overpass.areaName("""{"elements":[]}"""))
    }
}
