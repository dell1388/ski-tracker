package dev.skitracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StationsTest {
    private val points = """{"properties":{"gridId":"BOU","observationStations":"https://api.weather.gov/gridpoints/BOU/38,63/stations"}}"""
    private val stations = """{"type":"FeatureCollection","features":[
        {"geometry":{"type":"Point","coordinates":[-106.0,39.5]},"properties":{"stationIdentifier":"KCCU","name":"Copper Mountain","elevation":{"unitCode":"wmoUnit:m","value":3680.0}}},
        {"geometry":{"type":"Point","coordinates":[-106.1,39.6]},"properties":{"stationIdentifier":"KLXV","name":"Leadville"}}]}"""
    private val obs = """{"features":[
        {"properties":{"timestamp":"2026-12-19T16:00:00+00:00","textDescription":"Light Snow","temperature":{"value":-9.0},"windSpeed":{"value":18.5},"windGust":{"value":null}}},
        {"properties":{"timestamp":"2026-12-19T17:00:00+00:00","textDescription":"Light Snow","temperature":{"value":-7.5},"windSpeed":{"value":22.2},"windGust":{"value":40.7}}},
        {"properties":{"timestamp":"2026-12-19T18:00:00+00:00","textDescription":"Cloudy","temperature":{"value":null},"windSpeed":{"value":12.0}}}]}"""
    private val snotelStations = """[{"stationTriplet":"505:CO:SNTL","name":"Grizzly Peak","latitude":39.65,"longitude":-105.87,"elevation":11100.0},
        {"stationTriplet":"936:CO:SNTL","name":"Far Away","latitude":40.5,"longitude":-106.9,"elevation":9000.0}]"""
    private val snotelData = """[{"stationTriplet":"505:CO:SNTL","data":[
        {"stationElement":{"elementCode":"SNWD","storedUnitCode":"in"},"values":[{"date":"2026-12-18","value":30.0},{"date":"2026-12-19","value":34.0}]},
        {"stationElement":{"elementCode":"TMAX","storedUnitCode":"degF"},"values":[{"date":"2026-12-19","value":23.0}]},
        {"stationElement":{"elementCode":"TMIN","storedUnitCode":"degF"},"values":[{"date":"2026-12-19","value":5.0}]}]}]"""

    @Test
    fun nws() {
        assertEquals("https://api.weather.gov/gridpoints/BOU/38,63/stations", Nws.stationsUrl(points))
        val st = Nws.stations(stations)
        assertEquals("KCCU", st[0].id); assertEquals(39.5, st[0].lat); assertEquals(-106.0, st[0].lon)
        val r = assertNotNull(Nws.summarize(obs))
        assertEquals(-9.0, r.tempMinC); assertEquals(-7.5, r.tempMaxC); assertEquals(40.7, r.windMaxKmh)
        assertEquals("Light Snow", r.sky)
        assertNull(Nws.summarize("""{"features":[]}"""))
        assertTrue(Nws.observationsUrl("KCCU", 0, 3_600_000).endsWith("start=1970-01-01T00:00:00Z&end=1970-01-01T01:00:00Z"))
    }

    @Test
    fun snotel() {
        val all = Snotel.stations(snotelStations)
        val near = assertNotNull(Snotel.nearest(all, 39.605, -105.95))
        assertEquals("505:CO:SNTL", near.id)
        assertNull(Snotel.nearest(all, 45.0, -110.0))
        val r = assertNotNull(Snotel.reading(snotelData, "2026-12-19", "2026-12-18"))
        assertEquals(34 * 2.54, r.snowDepthCm!!, 1e-9); assertEquals(4 * 2.54, r.newSnowCm!!, 1e-9)
        assertEquals(-5.0, r.tempMaxC!!, 1e-9); assertEquals(-15.0, r.tempMinC!!, 1e-9)
    }

    @Test
    fun combinePrefersStations() {
        val nws = Nws.stations(stations)[0] to Nws.summarize(obs)!!
        val sn = Snotel.stations(snotelStations)[0] to Snotel.reading(snotelData, "2026-12-19", "2026-12-18")!!
        val model = Conditions("2026-12-19", -20.0, 0.0, 1.0, 50.0, 10.0, 3)
        val c = assertNotNull(Combine.of("2026-12-19", nws, sn, model, 39.605, -105.95))
        assertEquals(-9.0, c.tempMinC); assertEquals("Light Snow", c.sky); assertEquals(34 * 2.54, c.snowDepthCm!!, 1e-9)
        assertTrue(c.weatherSource!!.startsWith("NWS station KCCU Copper Mountain"))
        assertTrue(c.snowSource!!.startsWith("SNOTEL Grizzly Peak"))
        assertEquals(c, Weather.read(Weather.format(c)))
        val onlyModel = assertNotNull(Combine.of("2026-12-19", null, null, model, 39.605, -105.95))
        assertEquals("Open-Meteo model", onlyModel.weatherSource); assertEquals("Overcast", onlyModel.sky)
        assertNull(Combine.of("x", null, null, null, 0.0, 0.0))
    }
}
