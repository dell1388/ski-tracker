package dev.skitracker.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.ZoneId
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SharedDayTest {
    private val denver = ZoneId.of("America/Denver")

    private fun record(d: DemoData.Day, zone: ZoneId? = denver): DayRecord {
        val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps, d.motion)
        return DayRecord("${d.startMs}", s, TrailMatcher.match(s, Overpass.parse(d.pistesJson)), "Keystone", zone)
    }

    private val mine = record(DemoData.generateDay(1_766_757_600_000L, 7))
    private fun pack(d: DayRecord = mine, name: String = "Sam", demo: Boolean = false) = ByteArrayOutputStream().also { SharedDay.write(it, d, name, demo) }.toByteArray()
    private fun open(b: ByteArray, track: Boolean = true) = SharedDay.read(ByteArrayInputStream(b), "x", track)
    private fun text(b: ByteArray) = GZIPInputStream(ByteArrayInputStream(b)).bufferedReader().readText()
    private fun zip(s: String) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(s.toByteArray()) } }.toByteArray()
    private fun refused(b: ByteArray, says: String = "") = assertFailsWith<SharedDay.Bad> { open(b) }.also { assertTrue(says in it.message!!, it.message) }

    @Test fun aFriendSeesTheSameDay() {
        val bytes = pack(demo = true)
        val f = open(bytes)
        val a = mine.summary; val b = f.day.summary
        assertEquals("Sam", f.name); assertTrue(f.demo); assertEquals("Keystone", f.day.area); assertEquals(denver, f.day.zone)
        assertEquals(a.runCount, b.runCount); assertEquals(a.liftCount, b.liftCount); assertEquals(a.firstLiftMs, b.firstLiftMs)
        assertEquals(a.totalVerticalM, b.totalVerticalM, 0.1); assertEquals(a.topSpeedMps, b.topSpeedMps, 0.01)
        assertEquals(a.avgRunSpeedMps, b.avgRunSpeedMps, 0.01); assertEquals(a.runDistanceM, b.runDistanceM, 0.1)
        assertEquals(a.jumpCount, b.jumpCount); assertEquals(a.longestAirS, b.longestAirS, 0.001)
        assertEquals(a.runs.sumOf { TurnStats.of(a, it).count }, b.runs.sumOf { TurnStats.of(b, it).count })
        assertEquals(a.wipeouts.size, b.wipeouts.size)
        assertEquals(a.legs.map { it.type to it.startMs }, b.legs.map { it.type to it.startMs })
        assertEquals(mine.trails!!.map { it?.label }, f.day.trails!!.map { it?.label })
        // Runs keep every point, close to where it was.
        for ((x, y) in a.runs.zip(b.runs)) {
            val p = Insights.legPoints(a, x); val q = Insights.legPoints(b, y)
            assertEquals(p.map { it.tMs }, q.map { it.tMs })
            assertTrue(p.zip(q).all { (i, j) -> Geo.distanceM(i.lat, i.lon, j.lat, j.lon) < 0.2 && abs(i.altM - j.altM) < 0.06 && abs(i.speedMps - j.speedMps) < 0.006 })
        }
        println("shared file ${bytes.size / 1000} kB, ${b.track.size} of ${a.track.size} points")
        assertTrue(bytes.size < 2_000_000)
    }

    @Test fun theNumbersAloneAreTheSame() {
        val b = pack(); val whole = open(b).day; val quick = open(b, track = false).day
        assertEquals(whole.summary.legs, quick.summary.legs); assertEquals(whole.trails, quick.trails); assertTrue(quick.summary.track.isEmpty())
        assertEquals(whole.summary.startMs, quick.summary.startMs)
    }

    /** Moves [t] metres north of where it was. */
    private fun TrackPoint.north(m: Double) = copy(lat = lat + m / 111_320.0)

    @Test fun theCarAndTheTripToTownStayOut() {
        val s = mine.summary
        val from = Compare.startOf(s); val to = s.legs.last().endMs
        // Lunch far away, half an hour after some run.
        val gap = s.legs.zipWithNext().maxBy { (x, y) -> y.startMs - x.endMs }
        val a = gap.first.endMs + 60_000; val b = gap.second.startMs - 60_000
        assertTrue(b - a > 300_000, "the demo day has a lunch")
        val home = s.track.first().north(9_000.0)
        val drive = (1..600).map { home.copy(tMs = s.track.first().tMs - 700_000 + it * 1000L) }
        val track = drive + s.track.map { if (it.tMs in a..b) it.north(1_500.0) else it }
        val f = open(pack(mine.copy(summary = s.copy(startMs = track.first().tMs, track = track)))).day.summary
        assertEquals(from, f.track.first().tMs); assertTrue(f.track.last().tMs <= to)
        assertTrue(f.track.none { it.tMs in a..b }, "nothing from town")
        val ski = s.runs.flatMap { Insights.legPoints(s, it) } + s.lifts.flatMap { Insights.legPoints(s, it) }
        val coarse = ski.filterIndexed { i, _ -> i % 5 == 0 }
        for (p in f.track.filterIndexed { i, _ -> i % 50 == 0 }) assertTrue(coarse.any { Geo.distanceM(it.lat, it.lon, p.lat, p.lon) < SharedDay.NEAR_M + 60 })
        assertTrue("$home" !in text(pack())); assertEquals(s.runCount, f.runCount)
    }

    @Test fun aHikeAwayFromTheSlopesStaysOut() {
        val s = mine.summary
        val gap = s.legs.zipWithNext().maxBy { (x, y) -> y.startMs - x.endMs }
        val a = gap.first.endMs + 60_000; val b = gap.second.startMs - 60_000
        fun with(m: Double) = open(pack(mine.copy(trails = null, summary = s.copy(
            legs = (s.legs + Leg(LegType.CLIMB, a, b, 2800.0, 2850.0, 500.0, 1.0, 400.0, emptyList())).sortedBy { it.startMs },
            track = s.track.map { if (it.tMs in a..b) it.north(m) else it },
        )))).day.summary.legs.count { it.type == LegType.CLIMB }
        assertEquals(1, with(0.0)); assertEquals(0, with(900.0))
    }

    @Test fun namesAreMadeSafe() {
        assertEquals("Sam O", open(pack(name = "  Sam\t\u202EO\n")).name)
        assertEquals(SharedDay.MAX_NAME, open(pack(name = "x".repeat(500))).name.length)
        assertEquals("", open(pack(name = " ")).name)
        assertEquals("Zoë 雪 ⛷", open(pack(name = "Zoë 雪 ⛷")).name)
    }

    @Test fun otherFilesAreRefused() {
        refused("hello".toByteArray(), "isn't a Frostbyte day"); refused(ByteArray(0)); refused(zip("hello\n"), "isn't a Frostbyte day")
        refused(Random(1).nextBytes(5000)); refused(zip("x".repeat(100_000)), "isn't")
        refused(zip("frostbyte-day\t2\n"), "newer"); refused(zip("frostbyte-day\t1\n"), "damaged"); refused(zip("\n"))
    }

    @Test fun aCutOffFileIsRefused() {
        val b = pack()
        for (n in listOf(5, 100, b.size / 2, b.size - 9, b.size - 1)) refused(b.copyOf(n))
        val t = text(b)
        refused(zip(t.removeSuffix("end\n")), "damaged"); refused(zip(t.lines().dropLast(20).joinToString("\n")))
    }

    @Test fun nonsenseIsRefused() {
        val t = text(pack()).lines()
        fun with(at: Int, line: String) = zip(t.toMutableList().also { it[at] = line }.joinToString("\n"))
        val leg = t.indexOfFirst { it.startsWith("leg") }; val track = t.indexOfFirst { it.startsWith("track") }
        val c = t[leg].split('\t')
        for ((i, v) in listOf(1 to "SWIM", 2 to "-5", 3 to "9999999999999", 4 to "NaN", 5 to "1e9", 6 to "-1", 7 to "500", 8 to "Infinity", 9 to "x"))
            refused(with(leg, c.toMutableList().also { it[i] = v }.joinToString("\t")), "damaged")
        for (l in listOf("track\t99999999", "track\t-1", "track\t0", "track")) refused(with(track, l), "damaged")
        for (l in listOf("", "1", "-1\t0\t0\t0\t0", "0\t0\t0\t0\t0", "1000\t89000000\t0\t0\t0", "1000\t0\t0\t99999999\t0", "1000\t0\t0\t0\t-99999", "1000\t9223372036854775807\t0\t0\t0", "999999999\t0\t0\t0\t0"))
            refused(with(track + 5, l), "damaged")
        refused(with(1, "start\t5"), "damaged")
        // What a later version may add before the track does no harm.
        assertEquals(mine.summary.runCount, open(zip((t.take(track) + "mood\tgreat" + t.drop(track)).joinToString("\n"))).day.summary.runCount)
    }

    @Test fun damagedFilesNeverCrash() {
        val b = pack(); val t = text(b).toByteArray(); val r = Random(3)
        repeat(150) {
            val x = (if (it % 2 == 0) b else t).copyOf()
            repeat(1 + r.nextInt(4)) { x[r.nextInt(if (r.nextBoolean()) 3000 else x.size)] = r.nextInt().toByte() }
            try { open(if (it % 2 == 0) x else ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { g -> g.write(x) } }.toByteArray()) } catch (_: SharedDay.Bad) { }
        }
    }

    @Test fun aFileThatUnpacksToAlmostNothingButHugeIsStopped() {
        val o = ByteArrayOutputStream()
        GZIPOutputStream(o).use { g ->
            g.write("frostbyte-day\t1\nstart\t1766757600000\n".toByteArray())
            val row = "mood\tx\n".repeat(10_000).toByteArray(); repeat(1_000) { g.write(row) }
        }
        val rt = Runtime.getRuntime(); System.gc(); val before = rt.totalMemory() - rt.freeMemory()
        refused(o.toByteArray(), "damaged")
        System.gc(); assertTrue(rt.totalMemory() - rt.freeMemory() - before < 30_000_000)
        // And one that's simply big.
        refused(ByteArrayOutputStream().also { x -> GZIPOutputStream(x).use { g ->
            g.write("frostbyte-day\t1\nstart\t1766757600000\n".toByteArray())
            val r = Random(1); repeat(12_000) { g.write(("mood\t" + java.util.Base64.getEncoder().encodeToString(r.nextBytes(1000)) + "\n").toByteArray()) } } }.toByteArray(), "too big")
    }

    @Test fun aDayWithoutSkiingCantBeShared() {
        assertTrue(!SharedDay.hasSkiing(SessionSummary.empty())); assertTrue(SharedDay.hasSkiing(mine.summary))
        assertNull(open(pack(mine.copy(trails = null, zone = null, area = null))).day.trails)
    }

    // ---- comparing -------------------------------------------------------------------------

    @Test fun sameTimeMeansTheSameMoment() {
        val b = record(DemoData.generateDay(1_766_757_600_000L + 1_200_000, 8), null)
        assertEquals(TimeBase.CLOCK, Compare.usual(mine.summary, b.summary)); assertEquals(0, Compare.shift(mine, b, TimeBase.CLOCK))
        assertEquals(Compare.startOf(mine.summary), Compare.startOf(b.summary) + Compare.shift(mine, b, TimeBase.START))
    }

    @Test fun otherDaysMeetByTheClockOrTheFirstLift() {
        val vienna = ZoneId.of("Europe/Vienna")
        // Three days on, eight hours of time zone east.
        val b = record(DemoData.generateDay(1_766_757_600_000L + 3 * 86_400_000L, 8), vienna)
        assertEquals(TimeBase.START, Compare.usual(mine.summary, b.summary))
        val t = b.summary.startMs
        fun clock(ms: Long, z: ZoneId) = java.time.Instant.ofEpochMilli(ms).atZone(z).toLocalTime()
        assertEquals(clock(t, vienna), clock(t + Compare.shift(mine, b, TimeBase.CLOCK), denver))
        assertEquals(java.time.Instant.ofEpochMilli(mine.summary.startMs).atZone(denver).toLocalDate(), java.time.Instant.ofEpochMilli(t + Compare.shift(mine, b, TimeBase.CLOCK)).atZone(denver).toLocalDate())
        assertEquals(Compare.startOf(mine.summary), Compare.startOf(b.summary) + Compare.shift(mine, b, TimeBase.START))
    }

    @Test fun placesAreTold() {
        val t = mine.summary.track
        assertTrue(Compare.samePlace(t, t.map { it.north(3_000.0) })); assertTrue(!Compare.samePlace(t, t.map { it.north(60_000.0) }))
        assertTrue(!Compare.samePlace(t, emptyList()))
    }

    @Test fun verticalAddsUp() {
        val v = Compare.verticalSoFar(mine.summary)
        assertEquals(mine.summary.totalVerticalM, v.last().y, 0.01)
        assertTrue(v.zipWithNext().all { (a, b) -> b.y >= a.y - 1e-9 && b.x >= a.x })
        assertTrue(Compare.verticalSoFar(SessionSummary.empty()).isEmpty())
    }

    @Test fun theSameTrailIsPutSideBySide() {
        val b = record(DemoData.generateDay(1_766_757_600_000L + 86_400_000, 9))
        val x = RunQuery.fromDay(mine); val y = RunQuery.fromDay(b)
        val (i, j) = Compare.bestPair(x, y)!!
        assertEquals(x[i - 1].trailKey, y[j - 1].trailKey)
        assertEquals(x.filter { it.trailKey == x[i - 1].trailKey }.maxOf { it.leg.avgSpeedMps }, x[i - 1].leg.avgSpeedMps)
        val bare = RunQuery.fromDay(mine.copy(trails = null))
        assertEquals(bare.maxBy { it.leg.maxSpeedMps }.no, Compare.bestPair(bare, y)!!.first)
        assertNull(Compare.bestPair(emptyList(), y))
    }
}
