package dev.skitracker.core

import java.time.ZoneId
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ZoomTest {
    @Test
    fun zoomKeepsWhatIsUnderTheFingers() {
        val w = ZoomWindow.FULL.zoom(4.0, 0.3, 0.001)
        assertEquals(0.25, w.width, 1e-9)
        assertEquals(0.3, w.start + 0.3 * w.width, 1e-9)
        val back = w.zoom(0.25, 0.3, 0.001)
        assertEquals(0.0, back.start, 1e-9); assertEquals(1.0, back.end, 1e-9); assertTrue(back.isFull)
    }

    @Test
    fun staysInsideTheChart() {
        assertEquals(ZoomWindow.FULL, ZoomWindow.FULL.zoom(0.2, 0.9, 0.01))
        val w = ZoomWindow.FULL.zoom(1e9, 0.5, 0.02)
        assertEquals(0.02, w.width, 1e-9)
        assertEquals(1.0, w.pan(1000.0).end, 1e-9)
        assertEquals(0.0, w.pan(-1000.0).start, 1e-9)
        assertEquals(0.02, w.pan(-1000.0).width, 1e-9)
        // Zooming out next to an end can't leave the chart.
        val out = ZoomWindow(0.9, 1.0).zoom(0.5, 0.0, 0.01)
        assertTrue(out.start >= 0 && out.end <= 1.0 && abs(out.width - 0.2) < 1e-9)
        assertEquals(w, w.zoom(Double.NaN, 0.5, 0.01)); assertEquals(w, w.zoom(0.0, 0.5, 0.01))
        // A chart shorter than the closest zoom just stays whole.
        assertEquals(ZoomWindow.FULL, ZoomWindow.FULL.zoom(3.0, 0.5, 5.0))
    }

    @Test
    fun windowReachesBothEdgesAndKeepsPeaks() {
        val p = (0 until 10_000).map { ChartPoint(it * 10.0, if (it == 5_003) 99.0 else (it % 5).toDouble()) }
        val w = Insights.window(p, 49_995.0, 50_105.0, 500, { it.x }, { it.y })
        assertEquals(49_990.0, w.first().x); assertEquals(50_110.0, w.last().x); assertEquals(99.0, w.maxOf { it.y })
        val all = Insights.window(p, 0.0, 99_990.0, 400, { it.x }, { it.y })
        assertTrue(all.size <= 410); assertEquals(p.first(), all.first()); assertEquals(p.last(), all.last()); assertEquals(99.0, all.maxOf { it.y })
        // Between two points: just those two.
        assertEquals(2, Insights.window(p, 101.0, 102.0, 400, { it.x }, { it.y }).size)
        assertEquals(1, Insights.window(p.take(1), 0.0, 5.0, 400, { it.x }, { it.y }).size)
        assertTrue(Insights.window(emptyList<ChartPoint>(), 0.0, 1.0, 10, { it.x }, { it.y }).isEmpty())
    }
}

class HeatTest {
    private val k = 111_320.0

    /** A run straight south from (46, 7 + [eastM]) at [speed], standing [standS] seconds at 300 m. */
    private fun line(t0: Long, eastM: Double = 0.0, speed: Double = 10.0, standS: Int = 0, lengthM: Double = 1000.0): List<TrackPoint> {
        val kx = k * kotlin.math.cos(Math.toRadians(46.0))
        val out = ArrayList<TrackPoint>(); var d = 0.0; var t = t0
        while (d <= lengthM) {
            out += TrackPoint(t, 46.0 - d / k, 7.0 + eastM / kx, 2000 - d / 5, speed)
            if (d >= 300 && d < 300 + speed) repeat(standS) { t += 1000; out += out.last().copy(tMs = t, speedMps = 0.0) }
            d += speed; t += 1000
        }
        return out
    }

    private fun day(id: Long, runs: List<List<TrackPoint>>, area: String? = null, trail: String? = null): DayRecord {
        val legs = runs.map { Leg(LegType.RUN, it.first().tMs, it.last().tMs, it.first().altM, it.last().altM, 1000.0, 10.0, 100.0, emptyList()) }
        val s = SessionSummary(id, runs.last().last().tMs, legs, runs.flatten(), AltitudeSource.GPS)
        return DayRecord("$id", s, legs.map { l -> trail?.let { LegTrails(listOf(TrailSegment(it, null, l.startMs, l.endMs)), 1.0) } }, area)
    }

    @Test
    fun countsRunsNotSeconds() {
        // Three runs down the same line, one of them with ten minutes standing still.
        val d = day(0, listOf(line(0), line(1_000_000, standS = 600), line(3_000_000, eastM = 6.0)), trail = "Schoolmarm")
        val g = assertNotNull(HeatGrid.of(listOf(d)))
        assertEquals(3, g.maxRuns)
        for (m in listOf(20.0, 300.0, 700.0, 990.0)) {
            val c = assertNotNull(g.near(46.0 - m / k, 7.0, 30.0), "at $m m").cell
            assertEquals(3, c.runs, "at $m m"); assertEquals("Schoolmarm", c.trail); assertEquals(3_000_000, c.lastMs)
        }
        assertNull(g.near(46.0 - 500 / k, 7.0 + 300 / k, 30.0))
    }

    @Test
    fun speedIsPerRunAverage() {
        val g = assertNotNull(HeatGrid.of(listOf(day(0, listOf(line(0, speed = 8.0), line(1_000_000, speed = 16.0))))))
        val spot = assertNotNull(g.near(46.0 - 600 / k, 7.0, 30.0))
        assertTrue(Geo.distanceM(spot.lat, spot.lon, 46.0 - 600 / k, 7.0) < 5)
        val c = spot.cell
        assertEquals(12.0, c.avgSpeedMps, 0.01); assertEquals(16.0, c.topSpeedMps, 0.01)
    }

    @Test
    fun runsApartStayApartAndGapsStayEmpty() {
        val far = line(1_000_000, eastM = 120.0)
        val holed = line(0).filter { it.tMs !in 40_000..70_000 }
        val g = assertNotNull(HeatGrid.of(listOf(day(0, listOf(holed, far)))))
        assertEquals(1, g.maxRuns)
        assertNull(g.near(46.0 - 550 / k, 7.0, 25.0), "nothing drawn across the GPS gap")
        // Growing fills outwards without touching what's there.
        val a = g.bands { 0 }; val b = g.bands(2) { 0 }
        assertTrue(b.count { it >= 0 } > a.count { it >= 0 } && a.indices.all { a[it] < 0 || b[it] == a[it] })
    }

    @Test
    fun noRunsNoMap() {
        assertNull(HeatGrid.of(emptyList()))
        assertNull(HeatGrid.of(listOf(DayRecord("1", SessionSummary.empty(1)))))
    }

    @Test
    fun bands() {
        assertEquals(listOf("1", "2", "3"), HeatBands.runs(3).labels)
        val b = HeatBands.runs(40)
        assertEquals(listOf("1", "2–3", "4–7", "8–15", "16+"), b.labels)
        assertEquals(listOf(0, 1, 1, 2, 3, 4, 4), listOf(1.0, 2.0, 3.0, 4.0, 15.0, 16.0, 40.0).map { b.of(it) })
        assertEquals(listOf("1", "2–3", "4+"), HeatBands.runs(6).labels)
        val v = HeatBands.speeds((0..100).map { it * 0.2 }, 2.236936) // 0..45 mph
        assertTrue(v.size in 3..5 && v.labels.first().startsWith("<") && v.labels.last().endsWith("+"), "${v.labels}")
        assertEquals(1, HeatBands.speeds(emptyList(), 1.0).size)
        assertEquals(1, HeatBands.speeds(listOf(5.0, 5.0), 1.0).size)
    }

    @Test
    fun mountainsKeepDaysWithoutAName() {
        val a = day(0, listOf(line(0)), area = "Keystone")
        val b = day(86_400_000, listOf(line(86_400_000)))
        val farAway = line(2 * 86_400_000L).map { it.copy(lat = it.lat + 1) }
        val c = day(2 * 86_400_000L, listOf(farAway))
        val m = Mountains.group(listOf(b, c, a))
        assertEquals(listOf("Keystone", null), m.map { it.name })
        assertEquals(listOf(2, 1), m.map { it.days.size })
    }

    @Test
    fun demoSeason() {
        val start = java.time.ZonedDateTime.of(2026, 12, 19, 9, 0, 0, 0, ZoneId.of("America/Denver")).toInstant().toEpochMilli()
        val days = DemoData.season(5, start).map { d ->
            val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps, d.motion)
            DayRecord("${d.startMs}", s, TrailMatcher.match(s, Overpass.parse(d.pistesJson)), "Keystone")
        }
        val t = System.nanoTime()
        val g = assertNotNull(HeatGrid.of(days))
        val ms = (System.nanoTime() - t) / 1e6
        val runs = days.sumOf { it.summary.runCount }
        val counts = g.allCells().map { it.runs }
        val b = HeatBands.runs(g.maxRuns)
        println("demo heat: $runs runs, ${g.cols}x${g.rows} of ${g.cellM} m, ${g.cellCount} cells, max ${g.maxRuns}, bands ${b.labels} ${(0 until b.size).map { i -> counts.count { b.of(it.toDouble()) == i } }}, " +
            "speed ${HeatBands.speeds(g.allCells().map { it.avgSpeedMps }, 2.236936).labels}, ${ms.toInt()} ms")
        assertTrue(g.maxRuns in 3..runs)
        // Every point of every run is on a patch that knows about it.
        for (d in days) for (leg in d.summary.runs) {
            val p = Insights.legPoints(d.summary, leg)
            assertTrue(p.filterIndexed { i, _ -> i % 25 == 0 }.all { g.near(it.lat, it.lon, 20.0) != null })
        }
        assertTrue(g.allCells().count { it.trail != null } > g.cellCount / 2)
    }
}
