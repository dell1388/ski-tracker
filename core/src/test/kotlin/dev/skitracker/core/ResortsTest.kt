package dev.skitracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResortsTest {
    private val keystone = javaClass.getResource("/demo/keystone.json")!!.readText()
    private val hit = ResortHit("Keystone", null, 39.5815, -105.9437, true)
    private val r = Resort.build(hit, keystone, 1_000)

    private fun way(id: Int, lat: Double, lon: Double, tag: String, name: String) =
        """{"type":"way","id":$id,"tags":{$tag,"name":"$name"},"geometry":[{"lat":$lat,"lon":$lon},{"lat":${lat + 0.01},"lon":$lon}]}"""
    private fun lift(id: Int, lat: Double, lon: Double, name: String) = way(id, lat, lon, "\"aerialway\":\"chair_lift\"", name)
    private fun answer(vararg e: String) = """{"version":0.6,"elements":[${e.joinToString(",")}]}"""

    @Test fun keepsEveryLiftAndTrail() {
        val all = Overpass.parse(keystone)
        assertEquals(all.map { it.id }.toSet(), r.pistes.map { it.id }.toSet())
        assertTrue(r.liftCount in 10..20, "${r.liftCount} lifts")
        assertTrue(r.trailCount > 80, "${r.trailCount} trails")
        assertTrue(all.all { p -> r.contains(p.lats[0], p.lons[0]) })
    }

    @Test fun survivesSavingAndLoading() {
        val b = assertNotNull(Resort.parse(r.toJson()))
        assertEquals(r.name, b.name); assertEquals(1_000, b.savedMs)
        assertEquals(r.pistes.map { listOf(it.id, it.name, it.kind, it.detail) }, b.pistes.map { listOf(it.id, it.name, it.kind, it.detail) })
        for ((p, q) in r.pistes.zip(b.pistes)) for (k in p.lats.indices) assertEquals(p.lats[k], q.lats[k], 1e-6)
        assertEquals("Keystone", Overpass.areaName(r.toJson())) // and works as a day's own map data
        assertNull(Resort.parse("<html>")); assertNull(Resort.parse(keystone)); assertNull(Resort.parse(r.toJson().dropLast(40)))
    }

    @Test fun oddNamesSurvive() {
        val x = Resort.build(ResortHit("A \"B\" \\ C", null, 45.0, 7.0, true), answer(lift(1, 45.0, 7.0, "Été\\t\\\"x\\\"")), 0)
        val y = assertNotNull(Resort.parse(x.toJson()))
        assertEquals("A \"B\" \\ C", y.name); assertEquals("Été\t\"x\"", y.pistes[0].name)
    }

    @Test fun matchesADayLikeTheDaysOwnMap() {
        val d = DemoData.season(1, 1_700_000_000_000, seed = 3).first()
        val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps, d.motion)
        val box = assertNotNull(Overpass.bbox(s.track, 0.0))
        assertTrue(r.contains(box))
        assertEquals(TrailMatcher.match(s, Overpass.parse(d.pistesJson)).map { it?.label }, TrailMatcher.match(s, Overpass.parse(r.toJson())).map { it?.label })
    }

    @Test fun liftsForTheLiveState() {
        val a = r.liftArea()
        assertEquals(r.lifts.size, a.points.size)
        assertTrue(a.covers(39.6039, -105.9538))
        assertFalse(a.covers(39.48, -106.07)) // Breckenridge, 15 km off: not this resort's map
    }

    @Test fun aTownPicksTheBigResortNextToIt() {
        // One rope tow in town, the resort 6 km north, another resort 11 km south.
        val json = answer(
            way(1, 44.00, -72.0, "\"aerialway\":\"rope_tow\"", "Town tow"),
            lift(2, 44.055, -72.0, "One"), lift(3, 44.06, -72.005, "Two"), lift(4, 44.06, -71.995, "Three"), way(5, 44.06, -72.0, "\"piste:type\":\"downhill\"", "Run"),
            lift(6, 43.90, -72.0, "Far"),
            """{"type":"way","id":9,"center":{"lat":44.06,"lon":-72.0},"tags":{"landuse":"winter_sports","name":"Big Mountain"}}""",
        )
        val x = Resort.build(ResortHit("Smalltown", "Vermont", 44.0, -72.0, false), json, 0)
        assertEquals("Big Mountain", x.name)
        assertEquals(setOf("One", "Two", "Three", "Run"), x.pistes.map { it.name }.toSet())
        // The tow itself, asked for by its own ski area.
        assertEquals(listOf("Town tow"), Resort.build(ResortHit("Town Hill", null, 44.003, -72.0, true), json, 0).pistes.map { it.name })
    }

    @Test fun badAnswersAreErrors() {
        assertFailsWith<Exception> { Resort.build(hit, "<html>busy</html>", 0) }
        assertFailsWith<Exception> { Resort.build(hit, """{"remark":"runtime error: Query timed out","elements":[${lift(1, 39.6, -105.95, "A")}]}""", 0) }
        assertTrue(assertFailsWith<Exception> { Resort.build(hit, answer(), 0) }.message!!.contains("near Keystone"))
    }

    @Test fun tilesCoverTheResort() {
        val t = r.tiles.toSet()
        assertTrue(t.size in 60..Resort.MAX_TILES, "${t.size} tiles")
        for (p in r.pistes) for (k in p.lats.indices) for (z in 10..15) assertTrue(TileId(z, Resort.tx(p.lons[k], z), Resort.ty(p.lats[k], z)) in t)
        println("Keystone: ${t.groupingBy { it.z }.eachCount()}")
    }

    @Test fun searchAnswers() {
        val areas = ResortSearch.fromOverpass(answer("""{"type":"relation","id":1,"center":{"lat":43.62,"lon":-72.80},"tags":{"landuse":"winter_sports","name":"Killington Resort"}}"""))
        val places = ResortSearch.fromNominatim(
            """[{"category":"boundary","type":"administrative","name":"Killington","display_name":"Killington, Rutland County, Vermont, 05751, United States","lat":"43.67","lon":"-72.78"},
                {"category":"amenity","type":"cafe","name":"Killington Coffee","display_name":"x","lat":"1","lon":"2"}]""",
        )
        assertEquals(listOf(ResortHit("Killington", "Rutland County, Vermont, United States", 43.67, -72.78, false)), places)
        val m = ResortSearch.merge(areas, places)
        assertEquals(listOf("Killington Resort", "Killington"), m.map { it.name })
        assertEquals("Rutland County, Vermont, United States", m[0].where)
        assertEquals("Killington", ResortSearch.plain(" Killington Ski Resort ")); assertEquals("Mad River Glen", ResortSearch.plain("Mad River Glen"))
        assertTrue("~\"St[.] Anton.[(]x[)]\"" in ResortSearch.query("St. Anton\"(x)"))
    }

    @Test fun terrainShading() {
        // A plane rising to the east at 30°: lit less than flat ground seen from the north-west... and crossed by contours.
        val mpp = 156_543.034 * kotlin.math.cos(Math.toRadians(39.6)) / (1 shl 15)
        fun px(e: Double) = ((e + 32768) * 256).toInt()
        val y = Resort.ty(39.6, 15)
        val flat = Terrain.shade(IntArray(256 * 256) { px(3001.0) }, 256, 15, y)
        assertEquals(1, flat.toSet().size)
        val up = Terrain.shade(IntArray(256 * 256) { px(3000 + (it % 256) * mpp * 0.577) }, 256, 15, y)
        val lines = (1 until 255).count { x -> (up[x] and 0xFF) + 25 < (up[1 * 256 + 5] and 0xFF) }
        val expected = 256 * mpp * 0.577 / 20
        assertTrue(kotlin.math.abs(lines - expected) <= 2, "$lines lines, expected $expected")
        assertTrue(up.all { it ushr 24 == 0xFF })
    }
}
