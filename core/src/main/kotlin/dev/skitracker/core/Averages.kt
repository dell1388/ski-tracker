package dev.skitracker.core

/** One trip down a named trail or up a named lift. A run that comes back to the same trail makes one pass of it. */
data class Pass(
    val kind: PisteKind,
    val name: String,
    val detail: String?,
    /** 1-based number of the run (or lift ride) in its day. */
    val no: Int,
    val startMs: Long,
    /** Trails: time on this trail without the stops. Lifts: the whole ride, stoppages included. */
    val timeS: Double,
    val distanceM: Double,
    /** What [distanceM] took while moving. */
    val movingS: Double,
    val topSpeedMps: Double,
    /** Down for a trail, up for a lift. */
    val heightM: Double,
    /** Altitude of its middle, to tell the upper part of a trail from the lower. */
    val midAltM: Double,
    /** Lifts: the line before it; 0 if there was none, or none is known. */
    val waitS: Double = 0.0,
) {
    val avgSpeedMps: Double get() = if (movingS > 0) distanceM / movingS else 0.0
}

/** A [pass] and the day it was on. */
data class PassRef(val day: DayRecord, val pass: Pass)

/** Every pass of one trail or lift. */
class PlaceAverage(
    val kind: PisteKind,
    val name: String,
    val detail: String?,
    /** Ski area, when known. */
    val area: String?,
    /** Oldest first. */
    val passes: List<PassRef>,
    /** Those over the stretch you do most, which the average time is made of. */
    val usual: List<PassRef>,
) {
    val count: Int get() = passes.size
    val avgTimeS: Double = usual.map { it.pass.timeS }.average()
    /** Distance over moving time, all passes together. */
    val avgSpeedMps: Double = passes.sumOf { it.pass.movingS }.let { t -> if (t > 0) passes.sumOf { it.pass.distanceM } / t else 0.0 }
    val topSpeedMps: Double = passes.maxOf { it.pass.topSpeedMps }
    val quickest: PassRef = usual.minBy { it.pass.timeS }
    /** Average line, over the rides that had one; null if none did. */
    val avgWaitS: Double? = passes.map { it.pass.waitS }.filter { it > 0 }.takeIf { it.isNotEmpty() }?.average()
}

enum class PlaceSort(val label: String, val highFirst: Boolean) {
    COUNT("Most often", true), TIME("Avg time", false), SPEED("Avg speed", true), NAME("Name", false)
}

/**
 * Average times and speeds on each trail and lift.
 *
 * A run is cut up by the trails it went along, so a trail gets only its own part of a longer run.
 * The time is that of the stretch you do most: mixing in halves and quarters would make it say more
 * about where you turned off than about how fast you ski. The other passes count towards the speed.
 *
 * Every lift ride of the day counts once, on one lift, also a short one or one the map doesn't know:
 * the counts add up to the day's lifts.
 */
object Averages {
    /** Off the trail and back within this is still on it: a crossing, or a few trees. */
    const val REJOIN_MS = 30_000L
    /** Less than this on a trail is only crossing it. */
    const val MIN_TRAIL_M = 100.0
    /** The name for rides on lifts the map doesn't have. */
    const val UNMAPPED = "Lift not on the map"
    /** Less than this much of your longest pass of a trail doesn't count at all. */
    const val CLIPPED = 0.25
    /** Passes of the same stretch differ by no more than this in height, and in where their middle is. */
    const val SLACK = 0.25
    /** GPS altitude can be off by this much from day to day. */
    private const val ALT_OFF_M = 30.0
    private const val MOVING_MPS = 1.0
    private const val MAX_MPS = 60.0
    private const val FLAT_M = 25.0

    /** The day's passes, in order. */
    fun passes(d: DayRecord): List<Pass> {
        d.digest?.let { return it.passes }
        val trails = d.trails ?: return emptyList()
        val out = ArrayList<Pass>()
        var runs = 0
        var lifts = 0
        for ((i, leg) in d.summary.legs.withIndex()) {
            val kind = when (leg.type) { LegType.RUN -> PisteKind.RUN; LegType.LIFT -> PisteKind.LIFT; LegType.CLIMB -> continue }
            val no = if (kind == PisteKind.RUN) ++runs else ++lifts
            val on = trails.getOrNull(i)?.segments.orEmpty()
            if (kind == PisteKind.LIFT) {
                val ride = trails.getOrNull(i)?.primary ?: TrailSegment(UNMAPPED, null, leg.startMs, leg.endMs)
                pass(d.summary, leg, kind, no, on.filter { it.name == ride.name }.ifEmpty { listOf(ride) })?.let { out += it }
                continue
            }
            val named = on.filter { !it.name.startsWith("Unnamed") }
            for ((_, segs) in named.groupBy { key(it.name) }) pass(d.summary, leg, kind, no, segs)?.let { out += it }
        }
        return out
    }

    private fun key(name: String) = name.trim().lowercase()

    private fun pass(s: SessionSummary, leg: Leg, kind: PisteKind, no: Int, segs: List<TrailSegment>): Pass? {
        val lift = kind == PisteKind.LIFT
        val stretches = ArrayList<LongRange>()
        for (g in segs.sortedBy { it.startMs }) {
            val last = stretches.lastOrNull()
            if (last != null && g.startMs - last.last <= REJOIN_MS) stretches[stretches.size - 1] = last.first..maxOf(last.last, g.endMs)
            else stretches += g.startMs..g.endMs
        }
        if (lift) {
            if (stretches.first().first - leg.startMs <= REJOIN_MS) stretches[0] = leg.startMs..stretches[0].last
            if (leg.endMs - stretches.last().last <= REJOIN_MS) stretches[stretches.size - 1] = stretches.last().first..leg.endMs
        }
        val tr = s.track
        var dist = 0.0; var moving = 0.0; var hidden = 0.0; var top = 0.0; var height = 0.0
        var first = Double.NaN; var last = Double.NaN
        for (r in stretches) {
            val a = from(tr, r.first)
            val b = from(tr, r.last + 1) - 1
            if (b <= a) continue
            height += tr[a].altM - tr[b].altM
            if (first.isNaN()) first = tr[a].altM
            last = tr[b].altM
            for (i in a..b) top = maxOf(top, tr[i].speedMps)
            for (i in a + 1..b) {
                val p = tr[i - 1]; val q = tr[i]
                val dt = (q.tMs - p.tMs) / 1000.0
                if (dt <= 0) continue
                val d = Geo.distanceM(p.lat, p.lon, q.lat, q.lon)
                if (dt > 10) {
                    // No signal: the time counts if you came out further on, but nobody knows how far it really was.
                    if (d / dt >= MOVING_MPS) hidden += dt
                } else if ((p.speedMps + q.speedMps) / 2 >= MOVING_MPS && d / dt <= MAX_MPS) {
                    dist += d; moving += dt
                }
            }
        }
        val rode = stretches.sumOf { r -> r.last - r.first - s.pauses.sumOf { (minOf(it.last, r.last) - maxOf(it.first, r.first)).coerceAtLeast(0) } } / 1000.0
        if (!lift && dist < MIN_TRAIL_M) return null
        return Pass(
            kind, segs[0].name.trim(), segs[0].detail, no, stretches[0].first, if (lift) rode else moving + hidden, dist, moving, top,
            (if (lift) -height else height).coerceAtLeast(0.0), (first + last) / 2,
            // The line belongs to the lift it led to.
            if (lift && stretches[0].first - leg.startMs <= REJOIN_MS) leg.waitS else 0.0,
        )
    }

    /** Index of the first point at or after [t]. */
    private fun from(tr: List<TrackPoint>, t: Long): Int {
        var lo = 0; var hi = tr.size
        while (lo < hi) { val m = (lo + hi) ushr 1; if (tr[m].tMs < t) lo = m + 1 else hi = m }
        return lo
    }

    /** Averages over [days]. Trails of the same name at different ski areas stay apart. */
    fun of(days: List<DayRecord>): List<PlaceAverage> {
        val groups = Mountains.group(days)
        val placed = groups.flatMap { g -> g.days.map { it.id } }.toSet()
        // A day with rides but no run isn't at any mountain yet.
        val rest = days.filter { it.id !in placed }.groupBy { it.area }
        return groups.flatMap { places(it.days + rest[it.name].orEmpty(), it.name) } +
            rest.filterKeys { a -> groups.none { it.name == a } }.flatMap { places(it.value, it.key) }
    }

    fun ofDay(d: DayRecord): List<PlaceAverage> = places(listOf(d), d.area)

    private fun places(days: List<DayRecord>, area: String?): List<PlaceAverage> =
        days.flatMap { d -> passes(d).map { PassRef(d, it) } }
            .groupBy { it.pass.kind to key(it.pass.name) }
            .map { (_, all) ->
                val drop = all.maxOf { it.pass.heightM }
                // On the flat, height says nothing about how much of it was skied.
                val size = { r: PassRef -> if (drop >= FLAT_M) r.pass.heightM else r.pass.distanceM }
                val longest = all.maxOf(size)
                val counted = all.filter { it.pass.kind == PisteKind.LIFT || size(it) >= CLIPPED * longest }.sortedBy { it.pass.startMs }
                val last = counted.last().pass
                PlaceAverage(last.kind, last.name, last.detail, area, counted, usual(counted))
            }

    /** The passes of the stretch done most often; of two done equally often, the longer. */
    private fun usual(all: List<PassRef>): List<PassRef> =
        all.map { r -> r.pass.heightM to all.filter { same(r.pass, it.pass) } }.maxWith(compareBy({ it.second.size }, { it.first })).second

    private fun same(a: Pass, b: Pass): Boolean {
        val tall = maxOf(a.heightM, b.heightM)
        if (Math.abs(a.midAltM - b.midAltM) > maxOf(ALT_OFF_M, SLACK * tall)) return false
        fun alike(x: Double, y: Double) = minOf(x, y) >= (1 - SLACK) * maxOf(x, y)
        return if (tall >= FLAT_M) alike(a.heightM, b.heightM) else alike(a.distanceM, b.distanceM)
    }

    /** [reversed] flips the sort's natural order; ties go by name. */
    fun sort(places: List<PlaceAverage>, by: PlaceSort, reversed: Boolean = false): List<PlaceAverage> {
        val v: (PlaceAverage) -> Double = when (by) {
            PlaceSort.COUNT -> { p -> p.count.toDouble() }
            PlaceSort.TIME -> { p -> p.avgTimeS }
            PlaceSort.SPEED -> { p -> p.avgSpeedMps }
            PlaceSort.NAME -> { _ -> 0.0 }
        }
        val named = places.sortedBy { it.name.lowercase() }
        if (by == PlaceSort.NAME) return if (reversed) named.reversed() else named
        return if (by.highFirst != reversed) named.sortedByDescending(v) else named.sortedBy(v)
    }
}
