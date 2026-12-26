package dev.skitracker.core

/** A stretch of mountain you time yourself on: from one point to another. */
data class Segment(val id: String, val name: String, val startLat: Double, val startLon: Double, val endLat: Double, val endLon: Double) {
    val lengthM: Double get() = Geo.distanceM(startLat, startLon, endLat, endLon)
}

/** One time down a segment. */
data class Effort(val segment: Segment, val dayId: String, val dayStartMs: Long, val startMs: Long, val endMs: Long, val topSpeedMps: Double, val dropM: Double, val zone: java.time.ZoneId? = null) {
    val durationS: Double get() = (endMs - startMs) / 1000.0
}

object Segments {
    const val REACH_M = 30.0
    /** An effort must finish within this long of starting. */
    const val MAX_S = 20 * 60.0

    fun format(list: List<Segment>): String = list.joinToString("\n") {
        listOf(it.id, it.startLat, it.startLon, it.endLat, it.endLon, it.name.replace("\t", " ").replace("\n", " ")).joinToString("\t")
    }

    fun parse(text: String): List<Segment> = text.lines().mapNotNull { l ->
        val p = l.split("\t")
        if (p.size < 6) null else runCatching { Segment(p[0], p[5], p[1].toDouble(), p[2].toDouble(), p[3].toDouble(), p[4].toDouble()) }.getOrNull()
    }

    /** A segment from the [from]..[to] part of a run's track. */
    fun fromTrack(id: String, name: String, pts: List<TrackPoint>): Segment? {
        if (pts.size < 2) return null
        val a = pts.first(); val b = pts.last()
        return Segment(id, name, a.lat, a.lon, b.lat, b.lon)
    }

    /**
     * Every time the day's runs pass the start and then the end: closest approach to the start
     * (within [REACH_M]) to closest approach to the end, during skiing.
     */
    fun efforts(seg: Segment, dayId: String, s: SessionSummary): List<Effort> {
        val out = ArrayList<Effort>()
        for (leg in s.runs) {
            val pts = Insights.legPoints(s, leg)
            var i = 0
            while (i < pts.size) {
                val ds = Geo.distanceM(pts[i].lat, pts[i].lon, seg.startLat, seg.startLon)
                if (ds > REACH_M) { i++; continue }
                // Closest point to the start in this pass.
                var si = i
                while (i < pts.size && Geo.distanceM(pts[i].lat, pts[i].lon, seg.startLat, seg.startLon) <= REACH_M) {
                    if (Geo.distanceM(pts[i].lat, pts[i].lon, seg.startLat, seg.startLon) < Geo.distanceM(pts[si].lat, pts[si].lon, seg.startLat, seg.startLon)) si = i
                    i++
                }
                var ei = -1
                var j = si + 1
                while (j < pts.size && (pts[j].tMs - pts[si].tMs) / 1000.0 <= MAX_S) {
                    val de = Geo.distanceM(pts[j].lat, pts[j].lon, seg.endLat, seg.endLon)
                    if (de <= REACH_M && (ei < 0 || de < Geo.distanceM(pts[ei].lat, pts[ei].lon, seg.endLat, seg.endLon))) ei = j
                    else if (ei >= 0 && de > REACH_M) break
                    j++
                }
                if (ei > si) {
                    val part = pts.subList(si, ei + 1)
                    out += Effort(seg, dayId, s.startMs, pts[si].tMs, pts[ei].tMs, part.maxOf { it.speedMps }, pts[si].altM - pts[ei].altM)
                    i = ei + 1
                }
            }
        }
        return out
    }

    /** All efforts on [seg] across [days], quickest first. */
    fun leaderboard(seg: Segment, days: List<DayRecord>): List<Effort> = leaderboards(listOf(seg), days).getValue(seg.id)

    /** [leaderboard] for several segments, reading each day's track only once. By segment id. */
    fun leaderboards(segs: List<Segment>, days: List<DayRecord>): Map<String, List<Effort>> {
        val out = segs.associate { it.id to ArrayList<Effort>() }
        for (d in days) {
            // Days that never came near need no reading.
            val here = if (d.digest == null) segs else segs.filter { near(d.digest.box, it) }
            if (here.isEmpty()) continue
            val s = d.withTrack()
            for (g in here) efforts(g, d.id, s).mapTo(out.getValue(g.id)) { it.copy(zone = d.zone) }
        }
        return out.mapValues { (_, e) -> e.sortedBy { it.durationS } }
    }

    private fun near(b: Overpass.BBox?, g: Segment): Boolean {
        if (b == null) return false
        val lat = REACH_M * 1.5 / 111_320.0
        val lon = lat / kotlin.math.cos(Math.toRadians(g.startLat)).coerceAtLeast(0.05)
        return g.startLat in b.south - lat..b.north + lat && g.startLon in b.west - lon..b.east + lon
    }
}
