package dev.skitracker.core

import java.util.Locale

enum class PisteKind { RUN, LIFT }

/** One OpenStreetMap downhill piste or aerialway, as a polyline. */
class Piste(
    val id: Long,
    val name: String?,
    val kind: PisteKind,
    /** piste:difficulty for runs (novice/easy/intermediate/advanced/expert/freeride), aerialway type for lifts. */
    val detail: String?,
    val lats: DoubleArray,
    val lons: DoubleArray,
)

/** OpenStreetMap Overpass API: query for the area around a session, and parsing of the answer. */
object Overpass {
    const val ENDPOINT = "https://overpass-api.de/api/interpreter"
    /** A public server with the same data, for when the main one is overloaded. */
    const val MIRROR = "https://overpass.private.coffee/api/interpreter"

    data class BBox(val south: Double, val west: Double, val north: Double, val east: Double)

    /** Bounding box of the track plus a margin (metres). */
    fun bbox(track: List<TrackPoint>, marginM: Double = 500.0): BBox? {
        if (track.isEmpty()) return null
        val dLat = marginM / 111_320.0
        val midLat = Math.toRadians(track.sumOf { it.lat } / track.size)
        val dLon = marginM / (111_320.0 * kotlin.math.cos(midLat).coerceAtLeast(0.1))
        return BBox(
            track.minOf { it.lat } - dLat, track.minOf { it.lon } - dLon,
            track.maxOf { it.lat } + dLat, track.maxOf { it.lon } + dLon,
        )
    }

    /** Downhill pistes (ways and named route relations) and aerialways, with geometry. */
    fun query(b: BBox): String {
        val box = String.format(Locale.US, "%.5f,%.5f,%.5f,%.5f", b.south, b.west, b.north, b.east)
        return "[out:json][timeout:25];(" +
            "way[\"piste:type\"=\"downhill\"]($box);" +
            "relation[\"piste:type\"=\"downhill\"]($box);" +
            "way[\"aerialway\"]($box);" +
            ");out geom;" +
            // The ski area's name (tags only; its outline isn't needed).
            "(way[\"landuse\"=\"winter_sports\"][\"name\"]($box);relation[\"landuse\"=\"winter_sports\"][\"name\"]($box););out tags;"
    }

    fun parse(json: String): List<Piste> {
        val root = Json.parse(json) as? Map<*, *> ?: return emptyList()
        val elements = root["elements"] as? List<*> ?: return emptyList()
        val out = ArrayList<Piste>()
        for (e in elements) {
            val el = e as? Map<*, *> ?: continue
            val tags = el["tags"] as? Map<*, *> ?: emptyMap<String, Any?>()
            val id = (el["id"] as? Double)?.toLong() ?: continue
            val name = (tags["name"] ?: tags["piste:name"] ?: tags["ref"]) as? String
            when (el["type"]) {
                "way" -> {
                    val aerial = tags["aerialway"] as? String
                    val kind = when {
                        aerial != null && aerial !in IGNORED_AERIALWAYS -> PisteKind.LIFT
                        tags["piste:type"] == "downhill" -> PisteKind.RUN
                        else -> continue
                    }
                    val detail = if (kind == PisteKind.LIFT) aerial else tags["piste:difficulty"] as? String
                    geometry(el["geometry"])?.let { (la, lo) -> out += Piste(id, name, kind, detail, la, lo) }
                }
                "relation" -> {
                    // Route relations carry the trail name; members are often unnamed ways.
                    val detail = tags["piste:difficulty"] as? String
                    val members = el["members"] as? List<*> ?: continue
                    for ((k, m) in members.withIndex()) {
                        val mm = m as? Map<*, *> ?: continue
                        if (mm["type"] != "way") continue
                        geometry(mm["geometry"])?.let { (la, lo) ->
                            out += Piste(-(id * 1000 + k), name, PisteKind.RUN, detail, la, lo)
                        }
                    }
                }
            }
        }
        return out
    }

    /** Ski area name: a landuse=winter_sports area in the answer, or the file's own "name". */
    fun areaName(json: String): String? {
        val root = runCatching { Json.parse(json) }.getOrNull() as? Map<*, *> ?: return null
        val named = (root["elements"] as? List<*>).orEmpty().mapNotNull { e ->
            val tags = (e as? Map<*, *>)?.get("tags") as? Map<*, *> ?: return@mapNotNull null
            if (tags["landuse"] == "winter_sports") tags["name"] as? String else null
        }
        return named.firstOrNull() ?: root["name"] as? String
    }

    private val IGNORED_AERIALWAYS = setOf("pylon", "station", "goods", "zip_line")

    private fun geometry(g: Any?): Pair<DoubleArray, DoubleArray>? {
        val pts = (g as? List<*>)?.mapNotNull { p ->
            val m = p as? Map<*, *> ?: return@mapNotNull null
            val la = m["lat"] as? Double ?: return@mapNotNull null
            val lo = m["lon"] as? Double ?: return@mapNotNull null
            la to lo
        } ?: return null
        if (pts.size < 2) return null
        return DoubleArray(pts.size) { pts[it].first } to DoubleArray(pts.size) { pts[it].second }
    }
}
