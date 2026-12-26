package dev.skitracker.core

import java.io.File
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The season must look the same worked out from digests as from whole days. */
class DayDigestTest {
    private val dir = File.createTempFile("digest", "").also { it.delete(); it.mkdirs() }
    @AfterTest fun clean() { dir.deleteRecursively() }
    private val zone = ZoneId.of("America/Denver")

    /** A day the way the app has it: parsed back from its files. */
    private fun whole(d: DemoData.Day): DayRecord {
        fun <T> back(lines: List<String>, head: String, parse: (Sequence<String>) -> List<T>) = parse((listOf(head) + lines).asSequence())
        val s = SkiAnalyzer.analyze(
            back(d.gps.map(SessionCsv::gpsLine), SessionCsv.GPS_HEADER, SessionCsv::parseGps),
            back(d.baro.map(SessionCsv::baroLine), SessionCsv.BARO_HEADER, SessionCsv::parseBaro),
            back(d.jumps.map(SessionCsv::jumpLine), SessionCsv.JUMPS_HEADER, SessionCsv::parseJumps),
            back(d.motion.map(SessionCsv::motionLine), SessionCsv.MOTION_HEADER, SessionCsv::parseMotion),
        )
        return DayRecord("${d.startMs}", s, TrailMatcher.match(s, Overpass.parse(d.pistesJson)), "Keystone", zone)
    }

    private val full = DemoData.season(4, 1_766_757_600_000L).map(::whole)
    private val slim = full.map { d ->
        val f = File(dir, d.id)
        DayDigest.write(f, "key", d)
        assertNotNull(DayDigest.read(f, d.id, "key") { error("not needed") }).copy(zone = d.zone)
    }

    private fun <T> same(what: String, f: (List<DayRecord>) -> T) = assertEquals(f(full), f(slim), what)

    @Test fun theSeasonIsTheSame() {
        val a = Season.bySeason(full).single(); val b = Season.bySeason(slim).single()
        assertEquals(a.runs, b.runs); assertEquals(a.trails, b.trails)
        same("totals") { l -> l.map { d -> d.summary.run { listOf(startMs, endMs, totalVerticalM, topSpeedMps, runDistanceM, liftWaitS, totalTimeS, jumpCount, activeS) } } }
        same("time split") { l -> l.map { Timeline.totals(Timeline.of(it.summary)) } }
        same("run list") { l -> l.flatMap { RunQuery.fromDay(it, it.area) } }
        same("badges") { l -> Badges.evaluate(l) }
        same("mountains") { l -> Mountains.group(l).map { m -> m.name to m.days.map { it.id } } }
        same("unnamed mountains") { l -> Mountains.group(l.map { it.copy(area = null) }).map { m -> m.days.map { it.id } } }
    }

    @Test fun theHeatMapIsTheSame() {
        val a = assertNotNull(HeatGrid.of(full)); val b = assertNotNull(HeatGrid.of(slim))
        assertEquals(listOf(a.cols, a.rows, a.cellCount, a.maxRuns), listOf(b.cols, b.rows, b.cellCount, b.maxRuns))
        for ((x, y) in a.allCells().zip(b.allCells())) {
            assertEquals(x.runs, y.runs); assertEquals(x.trail, y.trail); assertEquals(x.lastMs, y.lastMs)
            assertEquals(x.avgSpeedMps, y.avgSpeedMps, 1e-5); assertEquals(x.topSpeedMps, y.topSpeedMps, 1e-5)
        }
    }

    @Test fun segmentTimesAreTheSame() {
        val run = full[1].summary.runs[3]
        val pts = Insights.legPoints(full[1].summary, run)
        val segs = listOf(
            Segments.fromTrack("1", "top", pts.subList(0, pts.size / 2))!!,
            Segments.fromTrack("2", "low", pts.subList(pts.size / 2, pts.size))!!,
            Segment("3", "elsewhere", 46.0, 7.0, 46.01, 7.0),
        )
        val a = Segments.leaderboards(segs, full); val b = Segments.leaderboards(segs, slim)
        assertTrue(a.getValue("1").isNotEmpty()); assertTrue(a.getValue("3").isEmpty())
        for (id in a.keys) {
            assertEquals(a[id]!!.map { it.startMs to it.endMs }, b[id]!!.map { it.startMs to it.endMs })
            for ((x, y) in a[id]!!.zip(b[id]!!)) { assertEquals(x.topSpeedMps, y.topSpeedMps, 1e-4); assertEquals(x.dropM, y.dropM, 1e-2) }
        }
    }

    @Test fun pointsComeBackExactly() {
        val s = full[0].summary; val pts = slim[0].digest!!.track()
        val want = s.track.filter { p -> s.runs.any { p.tMs in it.startMs..it.endMs } }
        assertEquals(want.map { Triple(it.tMs, it.lat, it.lon) }, pts.map { Triple(it.tMs, it.lat, it.lon) })
        for ((p, q) in want.zip(pts)) { assertEquals(p.altM, q.altM, 1e-3); assertEquals(p.speedMps, q.speedMps, 1e-5) }
    }

    @Test fun staleDamagedAndMissingFilesAreRefused() {
        val f = File(dir, full[0].id); val id = full[0].id
        assertNull(DayDigest.read(f, id, "other") { emptyList() })
        assertNull(DayDigest.read(File(dir, "none"), id, "key") { emptyList() })
        val b = f.readBytes()
        for (n in listOf(0, 3, 9, 40, 700)) { f.writeBytes(b.copyOf(n)); assertNull(DayDigest.read(f, id, "key") { emptyList() }, "cut to $n") }
        // Cut in the points only: they come from the day itself instead.
        f.writeBytes(b.copyOf(b.size - 100))
        assertEquals(1, assertNotNull(DayDigest.read(f, id, "key") { full[0].summary.track.take(1) }).digest!!.track().size)
    }

    @Test fun aDayWithNothingInIt() {
        val d = DayRecord("5", SessionSummary.empty(5)); val f = File(dir, "5")
        DayDigest.write(f, "k", d)
        val r = assertNotNull(DayDigest.read(f, "5", "k") { emptyList() })
        assertEquals(0, r.summary.runCount); assertNull(r.trails); assertNull(r.area)
        assertNull(HeatGrid.of(listOf(r))); assertTrue(Mountains.group(listOf(r)).isEmpty())
        assertTrue(Segments.leaderboards(listOf(Segment("1", "x", 1.0, 1.0, 2.0, 2.0)), listOf(r)).getValue("1").isEmpty())
    }
}
