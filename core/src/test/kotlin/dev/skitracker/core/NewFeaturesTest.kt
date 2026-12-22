package dev.skitracker.core

import java.time.ZoneId
import kotlin.math.tan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NewFeaturesTest {
    private val zone = ZoneId.of("America/Denver")
    private val start = java.time.ZonedDateTime.of(2026, 12, 19, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
    private val days = DemoData.season(4, start).mapIndexed { i, d ->
        val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps)
        DayRecord("d$i", s, TrailMatcher.match(s, Overpass.parse(d.pistesJson)), Overpass.areaName(d.pistesJson))
    }

    private fun terrarium(elev: Double): Int {
        val v = elev + 32768.0
        val r = (v / 256).toInt(); val g = (v - r * 256).toInt(); val b = ((v - r * 256 - g) * 256).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    @Test
    fun slopeOfAPlane() {
        val z = 14; val ty = 6230; val size = 256 // about 39.6° N
        val lat = Math.toDegrees(kotlin.math.atan(kotlin.math.sinh(Math.PI - 2 * Math.PI * (ty + 0.5) / (1 shl z))))
        val mpp = 156_543.034 * kotlin.math.cos(Math.toRadians(lat)) / (1 shl z)
        val px = IntArray(size * size) { i -> terrarium(3000.0 + (i % size) * mpp * tan(Math.toRadians(32.0))) }
        val d = Slope.degrees(px, size, z, ty)
        assertEquals(32.0, d[128 * size + 128], 0.5)
        assertEquals(0x99FF9800.toInt(), Slope.colorFor(32.0))
        assertEquals(0, Slope.colorFor(20.0))
        assertEquals(3000.0, Slope.elevation(terrarium(3000.0)), 0.01)
    }

    @Test
    fun segmentFindsItsOwnRun() {
        val d = days[0]
        val run = d.summary.runs.maxBy { it.verticalM }
        val pts = d.summary.track.filter { it.tMs in run.startMs..run.endMs }
        val part = pts.subList(pts.size / 5, pts.size * 4 / 5)
        val seg = Segments.fromTrack("s1", "Test", part)!!
        val e = Segments.efforts(seg, d.id, d.summary)
        assertTrue(e.isNotEmpty())
        val own = e.minBy { kotlin.math.abs(it.startMs - part.first().tMs) }
        assertEquals((part.last().tMs - part.first().tMs) / 1000.0, own.durationS, 15.0)
        assertTrue(own.dropM > 0)
        assertEquals(listOf(seg), Segments.parse(Segments.format(listOf(seg))))
        assertTrue(Segments.leaderboard(seg, days).zipWithNext().all { (a, b) -> a.durationS <= b.durationS })
    }

    @Test
    fun badges() {
        val b = Badges.evaluate(days, zone)
        println("BADGES " + b.filter { it.earnedMs != null }.map { it.title })
        assertTrue(b.first { it.id == "days1" }.earnedMs == days.first().summary.startMs)
        assertTrue(b.first { it.id == "vert10000" }.earnedMs != null, "demo days pass 10k ft")
        assertTrue(b.first { it.id == "days25" }.earnedMs == null && b.first { it.id == "days25" }.progress in 0.1..0.2)
        assertTrue(b.first { it.id == "powder" }.earnedMs == null)
        val withSnow = Badges.evaluate(days, zone, mapOf("d1" to Conditions("x", null, null, 20.0, null, null, null)))
        assertEquals(days[1].summary.startMs, withSnow.first { it.id == "powder" }.earnedMs)
    }

    @Test
    fun weather() {
        val json = """{"daily":{"time":["2026-12-18","2026-12-19"],"temperature_2m_max":[-2.5,-4.0],"temperature_2m_min":[-10.0,-12.5],
            "snowfall_sum":[8.4,3.5],"wind_speed_10m_max":[20.1,35.2],"weather_code":[73,3]},
            "hourly":{"time":["2026-12-19T11:00","2026-12-19T12:00"],"snow_depth":[0.9,0.92]}}"""
        val c = assertNotNull(Weather.parse(json))
        assertEquals("2026-12-19", c.date)
        assertEquals(-12.5, c.tempMinC); assertEquals(11.9, c.newSnowCm!!, 1e-9); assertEquals(92.0, c.snowDepthCm!!, 1e-9)
        assertEquals("Overcast", c.sky)
        assertEquals(c, Weather.read(Weather.format(c)))
        assertTrue(Weather.url(39.6, -105.95, start, nowMs = start + 86_400_000L, zone = zone).contains("start_date=2026-12-18&end_date=2026-12-19"))
    }
}
