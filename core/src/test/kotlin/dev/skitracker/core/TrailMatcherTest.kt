package dev.skitracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrailMatcherTest {

    private val day = SyntheticDay()
    private val summary = SkiAnalyzer.analyze(day.gps, day.baro, day.detectJumps())

    /** Polyline along the leg's track, shifted east by [eastM]. */
    private fun along(leg: Leg, eastM: Double, fromFrac: Double = 0.0, toFrac: Double = 1.0): Pair<DoubleArray, DoubleArray> {
        val pts = summary.track.filter { it.tMs in leg.startMs..leg.endMs }
        val a = (pts.size * fromFrac).toInt()
        val b = (pts.size * toFrac).toInt().coerceAtMost(pts.size)
        val sub = pts.subList(a, b).filterIndexed { i, _ -> i % 10 == 0 }
        val dLon = eastM / (111_320.0 * kotlin.math.cos(Math.toRadians(sub[0].lat)))
        return DoubleArray(sub.size) { sub[it].lat } to DoubleArray(sub.size) { sub[it].lon + dLon }
    }

    private fun pistes(): List<Piste> {
        val out = ArrayList<Piste>()
        var id = 1L
        summary.runs.forEachIndexed { i, run ->
            if (i == 1) {
                // Run 2 crosses from one trail onto another halfway down.
                val (la1, lo1) = along(run, 8.0, 0.0, 0.5)
                val (la2, lo2) = along(run, 8.0, 0.5, 1.0)
                out += Piste(id++, "Upper Ridge", PisteKind.RUN, "advanced", la1, lo1)
                out += Piste(id++, "Lower Gulch", PisteKind.RUN, "intermediate", la2, lo2)
            } else {
                val (la, lo) = along(run, 8.0)
                out += Piste(id++, "Trail ${i + 1}", PisteKind.RUN, "easy", la, lo)
            }
            // Decoy 300 m away must never win.
            val (dla, dlo) = along(run, 300.0)
            out += Piste(id++, "Decoy", PisteKind.RUN, "expert", dla, dlo)
        }
        summary.lifts.forEach { lift ->
            val (la, lo) = along(lift, 15.0)
            out += Piste(id++, "Summit Express", PisteKind.LIFT, "chair_lift", la, lo)
        }
        return out
    }

    @Test
    fun matchesRunsAndLifts() {
        val m = TrailMatcher.match(summary, pistes())
        val runs = summary.legs.indices.filter { summary.legs[it].type == LegType.RUN }
        val lifts = summary.legs.indices.filter { summary.legs[it].type == LegType.LIFT }

        assertEquals("Trail 1", m[runs[0]]?.label)
        assertEquals("Upper Ridge → Lower Gulch", m[runs[1]]?.label)
        assertEquals(2, m[runs[1]]!!.segments.size)
        assertEquals("Trail 3", m[runs[2]]?.primary?.name)
        for (i in runs) assertTrue(m[i]!!.coverage > 0.9, "coverage ${m[i]!!.coverage}")
        for (i in lifts) assertEquals("Summit Express", m[i]?.label)
        assertTrue(m.filterNotNull().none { t -> t.segments.any { it.name == "Decoy" } })
    }

    /** A ride in metres east and north of a made-up base, wobbling as GPS does, 2 m/s. */
    private fun ride(startMs: Long, a: Pair<Double, Double>, b: Pair<Double, Double>, rnd: java.util.Random): List<TrackPoint> {
        val n = (kotlin.math.hypot(b.first - a.first, b.second - a.second) / 2).toInt()
        var ex = 0.0; var ey = 0.0
        return List(n + 1) { i ->
            ex = ex * 0.97 + rnd.nextGaussian(); ey = ey * 0.97 + rnd.nextGaussian()
            val f = i.toDouble() / n
            TrackPoint(startMs + i * 1000, 45.0 + (a.second + (b.second - a.second) * f + ey) / 111_320, 10.0 + (a.first + (b.first - a.first) * f + ex) / 78_715, 1000 + f * 200, 2.0)
        }
    }

    private fun line(id: Long, name: String?, a: Pair<Double, Double>, b: Pair<Double, Double>, eastM: Double) = Piste(
        id, name, PisteKind.LIFT, "chair_lift", doubleArrayOf(45.0 + a.second / 111_320, 45.0 + b.second / 111_320),
        doubleArrayOf(10.0 + (a.first + eastM) / 78_715, 10.0 + (b.first + eastM) / 78_715),
    )

    @Test
    fun aRideIsOnOneLiftWhenTwoRunSideBySide() {
        // Bottoms 15 m apart, nearly the same line, one going on further up. The map is some metres off.
        val low = 0.0 to 0.0; val mid = 0.0 to 600.0; val low2 = -15.0 to 0.0; val top2 = 5.0 to 850.0
        val rnd = java.util.Random(7)
        val pts = ArrayList<TrackPoint>(); val legs = ArrayList<Leg>(); val want = ArrayList<String>()
        for (k in 0 until 12) {
            val long = k % 3 != 0
            val r = if (long) ride(k * 1_000_000L, low2, top2, rnd) else ride(k * 1_000_000L, low, mid, rnd)
            pts += r; want += if (long) "Long" else "Short"
            legs += Leg(LegType.LIFT, r.first().tMs, r.last().tMs, 1000.0, 1200.0, 600.0, 2.0, 300.0, emptyList())
        }
        val s = SessionSummary(0, pts.last().tMs, legs, pts, AltitudeSource.GPS)
        for (a in listOf(-8.0, 0.0, 8.0)) for (b in listOf(-8.0, 0.0, 8.0)) {
            val m = TrailMatcher.match(s, listOf(line(1, "Short", low, mid, a), line(2, "Long", low2, top2, b)))
            assertEquals(want, m.map { it!!.segments.single().name }, "map off by $a and $b")
        }
    }

    @Test
    fun aRideOnALiftTheMapLacksGetsNoName() {
        val r = ride(0, 0.0 to 0.0, 0.0 to 600.0, java.util.Random(1))
        val s = SessionSummary(0, r.last().tMs, listOf(Leg(LegType.LIFT, 0, r.last().tMs, 1000.0, 1200.0, 600.0, 2.0, 300.0, emptyList())), r, AltitudeSource.GPS)
        // One begins at the same place and goes elsewhere, one is across the valley.
        assertNull(TrailMatcher.match(s, listOf(line(1, "Other", 0.0 to 0.0, 600.0 to 100.0, 0.0), line(2, "Far", 300.0 to 0.0, 300.0 to 600.0, 0.0))).single())
        assertEquals("Unnamed chair lift", TrailMatcher.match(s, listOf(line(3, null, 0.0 to 0.0, 0.0 to 600.0, 5.0))).single()!!.label)
    }

    @Test
    fun liftsNeverMatchRunsAndFarAwayIsNull() {
        val onlyRuns = pistes().filter { it.kind == PisteKind.RUN && it.name == "Decoy" }
        val m = TrailMatcher.match(summary, onlyRuns)
        assertTrue(m.all { it == null })
    }

    @Test
    fun namedRelationBeatsUnnamedWayOnSameLine() {
        val run = summary.runs[0]
        val (la, lo) = along(run, 5.0)
        val (la2, lo2) = along(run, 8.0)
        val m = TrailMatcher.match(
            summary,
            listOf(
                Piste(1, null, PisteKind.RUN, "easy", la, lo),
                Piste(2, "Bunny Hill", PisteKind.RUN, "easy", la2, lo2),
            ),
        )
        assertEquals("Bunny Hill", m[summary.legs.indexOf(run)]?.label)
    }

    @Test
    fun parsesOverpassWaysRelationsAndLifts() {
        val json = """
            {"version":0.6,"elements":[
              {"type":"way","id":11,"tags":{"piste:type":"downhill","piste:difficulty":"easy","name":"Bear \"Paw\""},
               "geometry":[{"lat":39.1,"lon":-106.1},{"lat":39.2,"lon":-106.2}]},
              {"type":"way","id":12,"tags":{"aerialway":"chair_lift","name":"Lift A"},
               "geometry":[{"lat":39.1,"lon":-106.1},{"lat":39.15,"lon":-106.15}]},
              {"type":"way","id":13,"tags":{"aerialway":"pylon"},"geometry":[{"lat":1,"lon":1},{"lat":2,"lon":2}]},
              {"type":"relation","id":7,"tags":{"piste:type":"downhill","piste:difficulty":"advanced","name":"Corkscrew"},
               "members":[{"type":"way","ref":5,"role":"","geometry":[{"lat":39.3,"lon":-106.3},{"lat":39.31,"lon":-106.31},{"lat":39.32,"lon":-106.32}]},
                          {"type":"node","ref":9,"role":"","lat":1.0,"lon":2.0}]},
              {"type":"way","id":14,"tags":{"piste:type":"nordic"},"geometry":[{"lat":1,"lon":1},{"lat":2,"lon":2}]}
            ]}
        """.trimIndent()
        val p = Overpass.parse(json)
        assertEquals(3, p.size)
        assertEquals("Bear \"Paw\"", p[0].name)
        assertEquals(PisteKind.LIFT, p[1].kind)
        assertEquals("chair_lift", p[1].detail)
        assertEquals("Corkscrew", p[2].name)
        assertEquals("advanced", p[2].detail)
        assertEquals(3, p[2].lats.size)
        assertTrue(Overpass.query(Overpass.bbox(summary.track)!!).contains("piste:type"))
    }

    @Test
    fun emptyOrBadJson() {
        assertEquals(0, Overpass.parse("{\"elements\":[]}").size)
        assertNull(TrailMatcher.match(summary, emptyList()).firstOrNull())
    }
}
