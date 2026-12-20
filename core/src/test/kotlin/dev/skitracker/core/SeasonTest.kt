package dev.skitracker.core

import java.time.ZoneId
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SeasonTest {
    private val utc = ZoneId.of("UTC")

    @Test
    fun seasonLabelsSpanNewYear() {
        assertEquals("2026/27", Season.label(java.time.Instant.parse("2026-12-20T10:00:00Z").toEpochMilli(), utc))
        assertEquals("2026/27", Season.label(java.time.Instant.parse("2027-03-01T10:00:00Z").toEpochMilli(), utc))
        assertEquals("2027/28", Season.label(java.time.Instant.parse("2027-07-01T10:00:00Z").toEpochMilli(), utc))
        assertEquals("2099/00", Season.label(java.time.Instant.parse("2099-12-01T10:00:00Z").toEpochMilli(), utc))
    }

    @Test
    fun liftWaitAndSkiingShare() {
        val day = SyntheticDay()
        val s = SkiAnalyzer.analyze(day.gps, day.baro)
        assertEquals(0.0, s.lifts.first().waitS, "first lift of the day has no queue")
        for (l in s.lifts.drop(1)) assertTrue(abs(l.waitS - 183.0) < 15, "wait ${l.waitS}")
        assertTrue(abs(s.liftWaitS - 4 * 183.0) < 50, "total wait ${s.liftWaitS}")
        // 5 × 240 s skiing out of ~5 × 1040 s active.
        assertTrue(s.skiingFraction in 0.20..0.27, "skiing share ${s.skiingFraction}")
        assertTrue(s.otherS > 4 * 100, "standing at the top counts as other: ${s.otherS}")
    }

    @Test
    fun seasonAggregatesAndComparesTrails() {
        val zone = utc
        fun dayAt(iso: String, top: Double, seed: Int): DayRecord {
            val d = SyntheticDay(laps = 2, topSpeedMps = top, seed = seed)
            val shift = java.time.Instant.parse(iso).toEpochMilli() - d.gps.first().tMs
            val gps = d.gps.map { it.copy(tMs = it.tMs + shift) }
            val baro = d.baro.map { it.copy(tMs = it.tMs + shift) }
            val s = SkiAnalyzer.analyze(gps, baro)
            // Pretend run 1 was on "Bear Paw" and run 2 unnamed.
            val trails = s.legs.map { leg ->
                if (leg.type != LegType.RUN) null
                else if (leg == s.runs[0]) LegTrails(listOf(TrailSegment("Bear Paw", "easy", leg.startMs, leg.endMs)), 1.0)
                else LegTrails(listOf(TrailSegment("Unnamed easy run", "easy", leg.startMs, leg.endMs)), 1.0)
            }
            return DayRecord(iso, s, trails)
        }
        val days = listOf(
            dayAt("2026-12-20T15:00:00Z", 22.0, 1),
            dayAt("2027-01-10T15:00:00Z", 27.0, 2),
            dayAt("2025-02-01T15:00:00Z", 30.0, 3), // previous season
        )
        val seasons = Season.bySeason(days, zone)
        assertEquals(listOf("2026/27", "2024/25"), seasons.map { it.label })
        val cur = seasons[0]
        assertEquals(2, cur.dayCount)
        assertEquals(4, cur.runCount)
        assertTrue(abs(cur.totalVerticalM - 2400) < 150)
        assertEquals("2027-01-10T15:00:00Z", cur.fastestRun!!.dayId)
        assertTrue(abs(cur.fastestRun!!.leg.maxSpeedMps - 27.0) < 1.5)

        assertEquals(1, cur.trails.size, "unnamed runs are not compared")
        val bp = cur.trails[0]
        assertEquals("Bear Paw", bp.name)
        assertEquals(2, bp.count)
        assertEquals(listOf("2026-12-20T15:00:00Z", "2027-01-10T15:00:00Z"), bp.runs.map { it.dayId }, "oldest first")
        assertEquals("2027-01-10T15:00:00Z", bp.fastestTopSpeed.dayId)
        assertEquals(1, cur.topBySpeed(1).size)
    }
}
