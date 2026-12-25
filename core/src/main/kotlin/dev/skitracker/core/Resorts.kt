package dev.skitracker.core

import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.tan

/** A place found by name, to preload the ski resort at or near it. [skiArea]: mapped as a ski area itself. */
data class ResortHit(val name: String, val where: String?, val lat: Double, val lon: Double, val skiArea: Boolean)

/** Finding a resort by name: ski areas from Overpass, and any other place (the town next to it) from Nominatim. */
object ResortSearch {
    /** "Killington Ski Resort" is mapped as "Killington": the words that say what it is only get in the way. */
    fun plain(text: String): String = text.trim().replace(Regex("(?i)\\s+(ski\\s+(resort|area)|(mountain\\s+)?resort)$"), "")

    /** Ski areas anywhere whose name contains [text]. */
    fun query(text: String): String {
        val re = plain(text).map { c -> if (c in "\\.[]{}()*+?^$|") "[$c]".takeIf { c !in "\\^[]" } ?: "." else if (c == '"') '.' else c }.joinToString("")
        return "[out:json][timeout:25];(nwr[\"landuse\"=\"winter_sports\"][\"name\"~\"$re\",i];" +
            "relation[\"site\"=\"piste\"][\"name\"~\"$re\",i];);out tags center 30;"
    }

    fun nominatimUrl(text: String): String =
        "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=10&accept-language=en&q=" + java.net.URLEncoder.encode(plain(text), "UTF-8")

    fun fromOverpass(json: String): List<ResortHit> = elements(json).mapNotNull { el ->
        val tags = el["tags"] as? Map<*, *> ?: return@mapNotNull null
        val at = el["center"] as? Map<*, *> ?: el
        ResortHit(
            tags["name"] as? String ?: return@mapNotNull null, null,
            at["lat"] as? Double ?: return@mapNotNull null, at["lon"] as? Double ?: return@mapNotNull null, true,
        )
    }

    private val NOT_PLACES = setOf("highway", "shop", "amenity", "building", "office", "railway", "historic", "craft", "man_made")

    fun fromNominatim(json: String): List<ResortHit> {
        val list = Json.parse(json) as? List<*> ?: error("Not a search answer")
        return list.mapNotNull { e ->
            val m = e as? Map<*, *> ?: return@mapNotNull null
            if (m["category"] in NOT_PLACES) return@mapNotNull null
            val full = (m["display_name"] as? String).orEmpty().split(", ")
            val name = (m["name"] as? String)?.takeIf { it.isNotBlank() } ?: full.firstOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ResortHit(
                name, full.filter { it != name && it.none(Char::isDigit) }.takeLast(3).joinToString(", ").ifBlank { null },
                (m["lat"] as? String)?.toDoubleOrNull() ?: return@mapNotNull null,
                (m["lon"] as? String)?.toDoubleOrNull() ?: return@mapNotNull null,
                m["type"] == "winter_sports" || m["type"] == "ski_resort" || m["category"] == "piste",
            )
        }
    }

    /** One list, ski areas first, each place once. A ski area without a "where" borrows it from a neighbour. */
    fun merge(areas: List<ResortHit>, places: List<ResortHit>): List<ResortHit> {
        val out = ArrayList<ResortHit>()
        for (h in (areas + places).sortedByDescending { it.skiArea }) {
            if (out.any { it.name.equals(h.name, true) && Geo.distanceM(it.lat, it.lon, h.lat, h.lon) < 10_000 }) continue
            out += if (h.where != null) h
            else h.copy(where = places.filter { it.where != null }.minByOrNull { Geo.distanceM(it.lat, it.lon, h.lat, h.lon) }
                ?.takeIf { Geo.distanceM(it.lat, it.lon, h.lat, h.lon) < 15_000 }?.where)
        }
        return out
    }

    internal fun elements(json: String): List<Map<*, *>> {
        // An overloaded server may answer with a web page.
        val root = runCatching { Json.parse(json) }.getOrNull() as? Map<*, *> ?: error("The map server is busy")
        val e = root["elements"] as? List<*> ?: error("The map server is busy")
        // A server that ran out of time answers with whatever it had, plus this remark.
        check("error" !in (root["remark"] as? String).orEmpty()) { "The map server is busy" }
        return e.mapNotNull { it as? Map<*, *> }
    }
}

/** One map tile. */
data class TileId(val z: Int, val x: Int, val y: Int)

/** The map server answered, and there's no resort. Asking again won't help. */
class NothingThere(message: String) : Exception(message)

/**
 * A ski resort kept on the phone: every lift and trail inside [box]. Saved as JSON in the shape of
 * an Overpass answer, so a day can use the file as its own map data.
 */
class Resort(val name: String, val savedMs: Long, val box: Overpass.BBox, val pistes: List<Piste>) {
    val lat get() = (box.south + box.north) / 2
    val lon get() = (box.west + box.east) / 2
    val lifts: List<Piste> get() = pistes.filter { it.kind == PisteKind.LIFT }

    /** Trails as skiers count them: pieces with the same name are one. */
    val trailCount: Int by lazy {
        val runs = pistes.filter { it.kind == PisteKind.RUN }
        runs.mapNotNull { it.name?.trim()?.lowercase() }.distinct().size.takeIf { it > 0 } ?: runs.size
    }
    val liftCount: Int by lazy { lifts.map { it.name?.trim()?.lowercase() ?: it.id }.distinct().size }

    fun contains(lat: Double, lon: Double): Boolean = lat in box.south..box.north && lon in box.west..box.east
    fun contains(b: Overpass.BBox): Boolean = contains(b.south, b.west) && contains(b.north, b.east)

    fun liftArea(): LiftArea = LiftArea(lat, lon, lifts.map { LiftPoint(it.lats[0], it.lons[0]) }, box)

    /** Terrain tiles worth having: the whole box from far out, and close up only around lifts and trails. */
    val tiles: List<TileId> by lazy {
        val out = LinkedHashSet<TileId>()
        for (z in 10..13) {
            val pad = if (z <= 12) 1 else 0
            for (x in tx(box.west, z) - pad..tx(box.east, z) + pad) for (y in ty(box.north, z) - pad..ty(box.south, z) + pad) out += TileId(z, x, y)
        }
        near(14, 800.0, out)
        val close = LinkedHashSet(out).also { near(15, 400.0, it) }
        if (close.size <= MAX_TILES) close.toList() else out.toList()
    }

    private fun near(z: Int, m: Double, out: MutableSet<TileId>) {
        val dLat = m / 111_320.0
        val dLon = dLat / cos(Math.toRadians(lat)).coerceAtLeast(0.1)
        for (p in pistes) walk(p, m) { la, lo ->
            if (contains(la, lo)) for (x in tx(lo - dLon, z)..tx(lo + dLon, z)) for (y in ty(la + dLat, z)..ty(la - dLat, z)) out += TileId(z, x, y)
        }
    }

    fun toJson(): String = buildString {
        append("{\"name\":").append(quote(name)).append(",\"saved\":").append(savedMs)
        append(String.format(Locale.US, ",\"box\":[%.5f,%.5f,%.5f,%.5f]", box.south, box.west, box.north, box.east))
        append(",\"attribution\":\"Map data (c) OpenStreetMap contributors, ODbL\",\"elements\":[")
        pistes.forEachIndexed { i, p ->
            if (i > 0) append(',')
            append("{\"type\":\"way\",\"id\":").append(p.id).append(",\"tags\":{")
            if (p.kind == PisteKind.LIFT) append("\"aerialway\":").append(quote(p.detail ?: "yes"))
            else append("\"piste:type\":\"downhill\"").apply { p.detail?.let { append(",\"piste:difficulty\":").append(quote(it)) } }
            p.name?.let { append(",\"name\":").append(quote(it)) }
            append("},\"geometry\":[")
            for (k in p.lats.indices) {
                if (k > 0) append(',')
                append(String.format(Locale.US, "{\"lat\":%.6f,\"lon\":%.6f}", p.lats[k], p.lons[k]))
            }
            append("]}")
        }
        append("]}")
    }

    companion object {
        const val MAX_TILES = 700
        /** How far around the chosen place to look for lifts and trails. */
        const val HALF_BOX_M = 12_000.0
        /** Extra ground around the resort's lifts and trails: car parks, the way back to the base. */
        private const val MARGIN_M = 1_500.0
        /** Lifts and trails in touching squares of this size belong to the same resort. */
        private const val CELL_M = 1_000.0

        fun askBox(h: ResortHit): Overpass.BBox = grow(Overpass.BBox(h.lat, h.lon, h.lat, h.lon), HALF_BOX_M)

        fun query(h: ResortHit): String {
            val b = askBox(h)
            val box = String.format(Locale.US, "%.5f,%.5f,%.5f,%.5f", b.south, b.west, b.north, b.east)
            return "[out:json][timeout:50];(way[\"piste:type\"=\"downhill\"]($box);relation[\"piste:type\"=\"downhill\"]($box);way[\"aerialway\"]($box););out geom;" +
                "nwr[\"landuse\"=\"winter_sports\"][\"name\"]($box);out tags center;"
        }

        /** Picks the resort meant by [h] out of everything around it. Throws, with a readable reason, if there is none. */
        fun build(h: ResortHit, json: String, nowMs: Long): Resort {
            val areas = ResortSearch.elements(json).mapNotNull { el ->
                val tags = el["tags"] as? Map<*, *> ?: return@mapNotNull null
                if (tags["landuse"] != "winter_sports") return@mapNotNull null
                val at = el["center"] as? Map<*, *> ?: el
                Triple(tags["name"] as? String ?: return@mapNotNull null, at["lat"] as? Double ?: return@mapNotNull null, at["lon"] as? Double ?: return@mapNotNull null)
            }
            val all = Overpass.parse(json)
            if (all.isEmpty()) throw NothingThere("No lifts or trails are mapped near ${h.name}")

            // Squares with something in them, then groups of touching squares.
            val proj = TrailMatcher.Projection(h.lat, h.lon)
            val cells = HashMap<Pair<Int, Int>, MutableSet<Int>>()
            all.forEachIndexed { i, p ->
                walk(p, CELL_M / 2) { la, lo ->
                    val (x, y) = proj.xy(la, lo)
                    cells.getOrPut(floor(x / CELL_M).toInt() to floor(y / CELL_M).toInt()) { HashSet() } += i
                }
            }
            val left = HashSet(cells.keys)
            var best: Set<Int> = emptySet()
            var bestScore = -1.0
            while (left.isNotEmpty()) {
                val queue = ArrayDeque(listOf(left.first().also { left -= it }))
                val ids = HashSet<Int>()
                var near = Double.MAX_VALUE
                while (queue.isNotEmpty()) {
                    val (cx, cy) = queue.removeFirst()
                    ids += cells.getValue(cx to cy)
                    near = minOf(near, kotlin.math.hypot((cx + 0.5) * CELL_M, (cy + 0.5) * CELL_M))
                    for (dx in -1..1) for (dy in -1..1) (cx + dx to cy + dy).let { if (left.remove(it)) queue += it }
                }
                // Big and close wins. A ski area's own position counts for more than a town's.
                val size = ids.sumOf { if (all[it].kind == PisteKind.LIFT) 5.0 else 1.0 }
                val score = size / (1 + (near / if (h.skiArea) 2_000.0 else 5_000.0).pow(2))
                if (score > bestScore) { bestScore = score; best = ids }
            }
            val own = best.map { all[it] }
            val asked = askBox(h)
            val b = grow(
                Overpass.BBox(own.minOf { it.lats.min() }, own.minOf { it.lons.min() }, own.maxOf { it.lats.max() }, own.maxOf { it.lons.max() }), MARGIN_M,
            )
            // Beyond what was asked for there may be more that isn't here.
            val box = Overpass.BBox(maxOf(b.south, asked.south), maxOf(b.west, asked.west), minOf(b.north, asked.north), minOf(b.east, asked.east))
            val name = if (h.skiArea) h.name else areas.filter { it.second in box.south..box.north && it.third in box.west..box.east }
                .minByOrNull { Geo.distanceM(it.second, it.third, (box.south + box.north) / 2, (box.west + box.east) / 2) }?.first ?: h.name
            val inside = all.filter { p -> p.lats.indices.any { p.lats[it] in box.south..box.north && p.lons[it] in box.west..box.east } }
            return Resort(name, nowMs, box, inside)
        }

        /** A saved resort, or null if the file isn't one. */
        fun parse(json: String): Resort? = runCatching {
            val root = Json.parse(json) as Map<*, *>
            val b = (root["box"] as List<*>).map { it as Double }
            Resort(root["name"] as String, (root["saved"] as Double).toLong(), Overpass.BBox(b[0], b[1], b[2], b[3]), Overpass.parse(json))
        }.getOrNull()

        private fun grow(b: Overpass.BBox, m: Double): Overpass.BBox {
            val dLat = m / 111_320.0
            val dLon = dLat / cos(Math.toRadians((b.south + b.north) / 2)).coerceAtLeast(0.1)
            return Overpass.BBox(b.south - dLat, b.west - dLon, b.north + dLat, b.east + dLon)
        }

        /** Every point of a line, and points between them no more than [stepM] apart. */
        private inline fun walk(p: Piste, stepM: Double, at: (Double, Double) -> Unit) {
            at(p.lats[0], p.lons[0])
            for (k in 1 until p.lats.size) {
                val n = (Geo.distanceM(p.lats[k - 1], p.lons[k - 1], p.lats[k], p.lons[k]) / stepM).toInt() + 1
                for (i in 1..n) {
                    val f = i.toDouble() / n
                    at(p.lats[k - 1] + (p.lats[k] - p.lats[k - 1]) * f, p.lons[k - 1] + (p.lons[k] - p.lons[k - 1]) * f)
                }
            }
        }

        fun tx(lon: Double, z: Int): Int = floor((lon + 180) / 360 * (1 shl z)).toInt()
        fun ty(lat: Double, z: Int): Int = Math.toRadians(lat).let { r -> floor((1 - ln(tan(r) + 1 / cos(r)) / PI) / 2 * (1 shl z)).toInt() }

        private fun quote(s: String): String = buildString {
            append('"')
            for (c in s) when {
                c == '"' || c == '\\' -> append('\\').append(c)
                c < ' ' -> append(String.format("\\u%04x", c.code))
                else -> append(c)
            }
            append('"')
        }
    }
}

/** A plain terrain map (hill shading and contour lines) from Terrarium elevation tiles, for when there's no topo tile. */
object Terrain {
    /** Metres between contour lines at a zoom; every fifth is darker. */
    fun contourM(z: Int): Int = when { z >= 15 -> 20; z == 14 -> 40; z == 13 -> 100; z == 12 -> 200; else -> 500 }

    fun shade(pixels: IntArray, size: Int, z: Int, tileY: Int): IntArray {
        val e = FloatArray(size * size) { Slope.elevation(pixels[it]).toFloat() }
        val n = PI - 2 * PI * (tileY + 0.5) / 2.0.pow(z)
        val mpp = 156_543.034 / kotlin.math.cosh(n) / 2.0.pow(z) * (256.0 / size)
        val step = contourM(z)
        val out = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) {
            val x0 = maxOf(0, x - 1); val x1 = minOf(size - 1, x + 1); val y0 = maxOf(0, y - 1); val y1 = minOf(size - 1, y + 1)
            val dx = (e[y * size + x1] - e[y * size + x0]) / ((x1 - x0) * mpp)
            val dy = (e[y1 * size + x] - e[y0 * size + x]) / ((y1 - y0) * mpp)
            // Light from the north-west, 45° up.
            val light = ((0.5 * dx + 0.5 * dy + 0.7071) / kotlin.math.sqrt(1 + dx * dx + dy * dy)).coerceIn(0.0, 1.0)
            var r = 90 + 150 * light; var g = 92 + 150 * light; var b = 88 + 142 * light
            val c = floor(e[y * size + x] / step).toInt()
            val right = floor(e[y * size + x1] / step).toInt(); val below = floor(e[y1 * size + x] / step).toInt()
            if (c != right || c != below) {
                val a = if (Math.floorMod(maxOf(c, right, below), 5) == 0) 0.75 else 0.4
                r += (120 - r) * a; g += (75 - g) * a; b += (40 - b) * a
            }
            out[y * size + x] = (0xFF shl 24) or (r.toInt() shl 16) or (g.toInt() shl 8) or b.toInt()
        }
        return out
    }
}
