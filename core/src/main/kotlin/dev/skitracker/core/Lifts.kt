package dev.skitracker.core

import java.util.Locale

/** Where you get on a lift. */
data class LiftPoint(val lat: Double, val lon: Double)

/**
 * The lifts around a place, reduced to where you board them, small enough to keep for offline use.
 * OpenStreetMap draws a lift in its direction of travel, so the first point is the bottom station.
 */
data class LiftArea(val lat: Double, val lon: Double, val points: List<LiftPoint>, /** A preloaded resort's edges. */ val box: Overpass.BBox? = null) {

    /** True if [lat], [lon] is well inside the area that was asked for. */
    fun covers(lat: Double, lon: Double): Boolean = if (box != null) lat in box.south..box.north && lon in box.west..box.east else Geo.distanceM(this.lat, this.lon, lat, lon) <= COVER_M

    fun format(): String = buildString {
        append(String.format(Locale.US, "%.1f,%.1f\n", lat, lon))
        points.forEach { append(String.format(Locale.US, "%.6f,%.6f\n", it.lat, it.lon)) }
    }

    companion object {
        const val COVER_M = 20_000.0
        private const val HALF_BOX_M = 30_000.0

        /** The area's middle: rounded to about 10 km, so the map server never gets an exact position. */
        fun center(lat: Double, lon: Double): LiftPoint = LiftPoint(Math.round(lat * 10) / 10.0, Math.round(lon * 10) / 10.0)

        fun query(c: LiftPoint): String {
            val dLat = HALF_BOX_M / 111_320.0
            val dLon = dLat / kotlin.math.cos(Math.toRadians(c.lat)).coerceAtLeast(0.1)
            return String.format(
                Locale.US, "[out:json][timeout:25];way[\"aerialway\"](%.3f,%.3f,%.3f,%.3f);out geom;",
                c.lat - dLat, c.lon - dLon, c.lat + dLat, c.lon + dLon,
            )
        }

        /** Throws if [json] isn't a full answer, so a server error is never kept as "no lifts here". */
        fun fromOverpass(c: LiftPoint, json: String): LiftArea {
            val root = Json.parse(json) as? Map<*, *> ?: error("Not an Overpass answer")
            require(root["elements"] is List<*>) { "Not an Overpass answer" }
            require("error" !in (root["remark"] as? String).orEmpty()) { "Overpass gave up: ${root["remark"]}" }
            val pts = Overpass.parse(json).filter { it.kind == PisteKind.LIFT }.map { LiftPoint(it.lats[0], it.lons[0]) }
            return LiftArea(c.lat, c.lon, pts)
        }

        fun parse(text: String): LiftArea? {
            val pts = text.lines().filter { it.isNotBlank() }.map { l ->
                val f = l.split(',').map { it.toDoubleOrNull() ?: return null }
                if (f.size != 2) return null
                LiftPoint(f[0], f[1])
            }
            val c = pts.firstOrNull() ?: return null
            return LiftArea(c.lat, c.lon, pts.drop(1))
        }
    }
}
