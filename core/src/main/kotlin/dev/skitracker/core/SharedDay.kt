package dev.skitracker.core

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Somebody's ski day, as it came out of a shared file. */
class FriendDay(val name: String, val day: DayRecord, val demo: Boolean)

/**
 * A ski day in one file, to give to a friend: gzipped text, tab-separated, one thing a line.
 *
 * It holds the finished day (runs, lifts, turns, jumps, wipeouts, trail names) and the track from the
 * first lift or run to the last, so both sides see the same numbers. What came before and after stays
 * out, and so does everything more than [NEAR_M] from a run or lift: the way to the car, a trip to town.
 *
 * [read] takes files from anyone, so it believes nothing: sizes, counts and values all have limits.
 */
object SharedDay {
    const val EXTENSION = "frostbyte"
    const val NEAR_M = 150.0
    /** Nothing bigger is even opened; a long day is about 1 MB. */
    const val MAX_FILE = 10L * 1024 * 1024
    const val MAX_NAME = 30

    private const val MAGIC = "frostbyte-day"
    private const val VERSION = 1
    private const val MAX_TEXT = 60L * 1024 * 1024
    private const val MAX_LINE = 2_000
    private const val MAX_POINTS = 600_000
    private const val MAX_LEGS = 2_000
    private const val MAX_THINGS = 100_000
    private const val MAX_DAY_MS = 48 * 3_600_000L
    private const val MAX_MPS = 70.0
    /** Off the runs one point in this many ms is plenty. */
    private const val SPARSE_MS = 2_000L

    /** A file that can't be used; the message is for the person who opened it. */
    class Bad(message: String) : IOException(message)

    /** True if there's anything of [s] to share. */
    fun hasSkiing(s: SessionSummary): Boolean = s.track.isNotEmpty() && s.legs.any { it.type != LegType.CLIMB }

    // ---- what goes in ----------------------------------------------------------------------

    /** The part of the day that is given away. */
    fun trim(d: DayRecord): DayRecord {
        val s = d.summary
        val ski = s.legs.filter { it.type != LegType.CLIMB }.sortedBy { it.startMs }
        require(ski.isNotEmpty()) { "No runs or lifts" }
        val from = ski.first().startMs
        val to = ski.maxOf { it.endMs }
        val near = Near(s.track.first())
        // Both lists are in order of time, so one walk through them does.
        fun each(block: (TrackPoint, Leg?) -> Unit) {
            var k = 0
            for (p in s.track) {
                if (p.tMs < from || p.tMs > to) continue
                while (k < ski.size - 1 && ski[k].endMs < p.tMs) k++
                block(p, ski[k].takeIf { p.tMs in it.startMs..it.endMs })
            }
        }
        each { p, leg -> if (leg != null) near.add(p) }
        val track = ArrayList<TrackPoint>()
        val far = ArrayList<LongRange>()
        var last = Long.MIN_VALUE
        var lastLeg: Leg? = null
        each { p, leg ->
            if (leg == null && !near.has(p)) { far += p.tMs..p.tMs; return@each }
            // Every point of a run, and where each leg begins and ends.
            val whole = leg?.type == LegType.RUN || leg !== lastLeg || leg != null && p.tMs == leg.endMs
            if (p.tMs > last && (whole || p.tMs - last >= SPARSE_MS)) { track += p; last = p.tMs }
            lastLeg = leg
        }
        val keep = s.legs.withIndex().filter { (_, l) ->
            l.type != LegType.CLIMB || l.startMs >= from && l.endMs <= to && far.none { it.first in l.startMs..l.endMs }
        }
        val runs = keep.map { it.value }.filter { it.type == LegType.RUN }
        fun onRun(t: Long) = runs.any { t in it.startMs..it.endMs }
        val legs = keep.map { (_, l) -> if (l.startMs == from) l.copy(waitS = 0.0) else l }
        return DayRecord(
            d.id,
            SessionSummary(
                track.first().tMs, track.last().tMs, legs, track, s.altitudeSource,
                turns = s.turns.filter { onRun((it.startMs + it.endMs) / 2) }, falls = s.wipeouts,
            ),
            d.trails?.let { t -> keep.map { t.getOrNull(it.index) } }, d.area, d.zone,
        )
    }

    /** Ground within [NEAR_M] of the runs and lifts, in squares that size. */
    private class Near(origin: TrackPoint) {
        private val ky = 111_320.0 / NEAR_M
        private val kx = ky * cos(Math.toRadians(origin.lat)).coerceAtLeast(0.05)
        private val cells = HashMap<Long, ArrayList<TrackPoint>>()
        private fun cx(p: TrackPoint) = floor(p.lon * kx).toLong()
        private fun cy(p: TrackPoint) = floor(p.lat * ky).toLong()
        private fun key(x: Long, y: Long) = x * 100_000_000L + y

        fun add(p: TrackPoint) {
            val c = cells.getOrPut(key(cx(p), cy(p))) { ArrayList() }
            // A few metres between points is close enough to measure from.
            if (c.lastOrNull()?.let { Geo.distanceM(it.lat, it.lon, p.lat, p.lon) < 5 } != true) c += p
        }

        fun has(p: TrackPoint): Boolean {
            for (x in cx(p) - 1..cx(p) + 1) for (y in cy(p) - 1..cy(p) + 1)
                if (cells[key(x, y)]?.any { Geo.distanceM(it.lat, it.lon, p.lat, p.lon) <= NEAR_M } == true) return true
            return false
        }
    }

    /** Text that can be shown safely: one line, no tricks with writing direction, not endless. */
    fun clean(s: String, max: Int = 100): String =
        s.map { if (it.isISOControl() || it in '\u2028'..'\u2029') ' ' else it }
            // The joiner that makes one emoji out of several may stay.
            .filterNot { it.category == CharCategory.FORMAT && it != '\u200D' }
            .joinToString("").replace(Regex(" {2,}"), " ").trim().take(max).trimEnd { it == ' ' || it.isHighSurrogate() }

    /** Writes [d], trimmed, as a file from [name]. */
    fun write(out: OutputStream, d: DayRecord, name: String, demo: Boolean = false) {
        val t = trim(d)
        val s = t.summary
        val t0 = s.startMs
        GZIPOutputStream(out, 65_536).bufferedWriter().use { w ->
            fun line(vararg v: Any?) { v.joinTo(w, "\t") { it?.toString() ?: "" }; w.write("\n") }
            fun r(v: Double) = if (v.isFinite()) ((v * 1000).roundToLong() / 1000.0).toString() else "0"
            line(MAGIC, VERSION)
            line("name", clean(name, MAX_NAME))
            if (demo) line("demo")
            line("start", t0)
            t.zone?.let { line("zone", it.id) }
            t.area?.let { line("area", clean(it)) }
            s.legs.forEachIndexed { i, l ->
                line("leg", l.type.name, l.startMs - t0, l.endMs - t0, r(l.startAltM), r(l.endAltM), r(l.distanceM), r(l.maxSpeedMps), r(l.movingS), r(l.waitS))
                for (j in l.jumps) line("jump", j.takeoffMs - t0, j.landMs - t0, r(j.landingG))
                val names = t.trails?.getOrNull(i) ?: return@forEachIndexed
                line("trails", r(names.coverage))
                for (g in names.segments) line("trail", g.startMs - t0, g.endMs - t0, clean(g.name), g.detail?.let { clean(it) })
            }
            for (x in s.turns) line("turn", x.startMs - t0, x.endMs - t0, if (x.left) "L" else "R", r(x.headingDeg), r(x.peakG), r(x.speedMps), r(x.pitchDeg), if (x.landing) 1 else 0)
            for (f in s.falls) line("fall", f.tMs - t0, r(f.speedMps), r(f.joltG), r(f.stoppedS))
            line("track", s.track.size)
            // Each point as the change from the one before it: 11 cm, 10 cm of height, 1 cm/s.
            var pt = 0L; var pla = 0; var plo = 0; var pa = 0; var pv = 0
            for (p in s.track) {
                val la = (p.lat * 1e6).roundToInt(); val lo = (p.lon * 1e6).roundToInt()
                val a = if (p.altM.isFinite()) (p.altM.coerceIn(ALT) * 10).roundToInt() else pa
                val v = if (p.speedMps.isFinite()) (p.speedMps.coerceIn(0.0, MAX_MPS) * 100).roundToInt() else pv
                line(p.tMs - t0 - pt, la - pla, lo - plo, a - pa, v - pv)
                pt = p.tMs - t0; pla = la; plo = lo; pa = a; pv = v
            }
            line("end")
        }
    }

    // ---- what comes back -------------------------------------------------------------------

    /**
     * Reads a shared day; [id] names it from then on. Without [track] only the numbers, which is
     * quick. Throws [Bad] for anything that isn't a whole, sensible day.
     */
    fun read(input: InputStream, id: String, track: Boolean = true): FriendDay = try {
        Reader(input).day(id, track)
    } catch (e: Bad) {
        throw e
    } catch (e: IOException) {
        // Not gzip at all, or cut off in the middle.
        throw Bad(if (e is java.util.zip.ZipException) NOT_ONE else CUT)
    }

    private const val NOT_ONE = "This isn't a Frostbyte day."
    private const val CUT = "The file is damaged or cut off. Ask for it again."
    private const val NEWER = "This day comes from a newer Frostbyte. Update yours first."

    private class Reader(raw: InputStream) {
        private val input = BufferedInputStream(GZIPInputStream(Limited(raw, MAX_FILE), 65_536), 65_536)
        private var taken = 0L
        private val buf = ByteArray(MAX_LINE)

        /** The next line's parts, or null at the end. Never holds more than [MAX_LINE]. */
        private fun next(): List<String>? {
            var n = 0
            while (true) {
                val b = input.read()
                if (b < 0) { if (n > 0) throw Bad(CUT); return null }
                if (++taken > MAX_TEXT) throw Bad(CUT)
                if (b == '\n'.code) return String(buf, 0, n, Charsets.UTF_8).split('\t')
                if (n == MAX_LINE) throw Bad(NOT_ONE)
                buf[n++] = b.toByte()
            }
        }

        private var t0 = 0L

        private fun List<String>.long(i: Int): Long = getOrNull(i)?.toLongOrNull() ?: throw Bad(CUT)
        private fun List<String>.time(i: Int): Long = t0 + long(i).also { if (it !in 0..MAX_DAY_MS) throw Bad(CUT) }
        private fun List<String>.num(i: Int, range: ClosedFloatingPointRange<Double>): Double =
            getOrNull(i)?.toDoubleOrNull()?.takeIf { it in range } ?: throw Bad(CUT)
        private fun <T> MutableList<T>.room(max: Int, v: T) { if (size >= max) throw Bad(CUT); add(v) }

        private class Open(val leg: Leg) {
            val jumps = ArrayList<Jump>()
            var coverage: Double? = null
            val names = ArrayList<TrailSegment>()
        }

        fun day(id: String, withTrack: Boolean): FriendDay {
            val head = next()
            if (head?.get(0) != MAGIC) throw Bad(NOT_ONE)
            if (head.long(1) > VERSION) throw Bad(NEWER)
            var name = ""; var demo = false; var area: String? = null; var zone: java.time.ZoneId? = null
            val legs = ArrayList<Open>()
            val turns = ArrayList<Turn>()
            val falls = ArrayList<Wipeout>()
            while (true) {
                val c = next() ?: throw Bad(CUT)
                if (c[0] !in listOf("name", "demo", "start", "zone", "area") && t0 == 0L) throw Bad(CUT)
                when (c[0]) {
                    "name" -> name = clean(c.getOrElse(1) { "" }, MAX_NAME)
                    "demo" -> demo = true
                    // 2015 to 2100.
                    "start" -> t0 = c.long(1).also { if (it !in 1_420_000_000_000L..4_102_444_800_000L) throw Bad(CUT) }
                    "zone" -> zone = Zones.parse(c.getOrNull(1))
                    "area" -> area = clean(c.getOrElse(1) { "" }).ifEmpty { null }
                    "leg" -> {
                        val type = LegType.entries.firstOrNull { it.name == c.getOrNull(1) } ?: throw Bad(CUT)
                        val a = c.time(2); val b = c.time(3)
                        if (b < a || legs.lastOrNull()?.let { a < it.leg.startMs } == true) throw Bad(CUT)
                        legs.room(MAX_LEGS, Open(Leg(type, a, b, c.num(4, ALT), c.num(5, ALT), c.num(6, 0.0..1e6), c.num(7, 0.0..MAX_MPS), c.num(8, 0.0..2e5), emptyList(), c.num(9, 0.0..2e5))))
                    }
                    "jump" -> (legs.lastOrNull() ?: throw Bad(CUT)).jumps.room(1_000, Jump(c.time(1), c.time(2), c.num(3, 0.0..200.0)).also { if (it.airtimeS !in 0.0..30.0) throw Bad(CUT) })
                    "trails" -> (legs.lastOrNull() ?: throw Bad(CUT)).coverage = c.num(1, 0.0..1.01)
                    "trail" -> (legs.lastOrNull() ?: throw Bad(CUT)).names.room(1_000, TrailSegment(clean(c.getOrElse(3) { "" }).ifEmpty { "Unnamed" }, clean(c.getOrElse(4) { "" }).ifEmpty { null }, c.time(1), c.time(2)))
                    "turn" -> turns.room(MAX_THINGS, Turn(c.time(1), c.time(2), c.getOrNull(3) == "L", c.num(4, 0.0..3600.0), c.num(5, 0.0..200.0), c.num(6, 0.0..MAX_MPS), c.num(7, -90.0..90.0), c.getOrNull(8) == "1"))
                    "fall" -> falls.room(1_000, Wipeout(c.time(1), c.num(2, 0.0..MAX_MPS), c.num(3, 0.0..200.0), c.num(4, 0.0..2e5)))
                    "track" -> {
                        val n = c.long(1)
                        if (n !in 2..MAX_POINTS || legs.none { it.leg.type != LegType.CLIMB }) throw Bad(CUT)
                        val pts = if (withTrack) points(n.toInt()) else emptyList()
                        val end = if (withTrack) pts.last().tMs else legs.maxOf { it.leg.endMs }
                        val s = SessionSummary(t0, end, legs.map { it.leg.copy(jumps = it.jumps) }, pts, AltitudeSource.GPS, turns = turns, falls = falls)
                        val trails = legs.map { o -> o.coverage?.let { LegTrails(o.names, it) } }.takeIf { l -> l.any { it != null } }
                        return FriendDay(name, DayRecord(id, s, trails, area, zone), demo)
                    }
                    // Something a later version added that this one can do without.
                    else -> Unit
                }
            }
        }

        private fun points(n: Int): List<TrackPoint> {
            val out = ArrayList<TrackPoint>(minOf(n, 100_000))
            var t = 0L; var la = 0L; var lo = 0L; var a = 0L; var v = 0L
            for (i in 0 until n) {
                val c = next() ?: throw Bad(CUT)
                val dt = c.long(0)
                // One bad number would throw off everything after it.
                if (dt < 0 || i > 0 && dt == 0L || (1..4).any { abs(c.long(it)) > 360_000_000 }) throw Bad(CUT)
                t += dt; la += c.long(1); lo += c.long(2); a += c.long(3); v += c.long(4)
                val p = TrackPoint(t0 + t, la / 1e6, lo / 1e6, a / 10.0, v / 100.0)
                if (t > MAX_DAY_MS || p.lat !in -85.0..85.0 || p.lon !in -180.0..180.0 || p.altM !in ALT || p.speedMps !in 0.0..MAX_MPS) throw Bad(CUT)
                out += p
            }
            if (next()?.get(0) != "end") throw Bad(CUT)
            // Reading to the very end is what makes gzip check its checksum.
            if (next() != null) throw Bad(CUT)
            return out
        }
    }

    private val ALT = -1_000.0..9_500.0

    private class Limited(private val input: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int {
            val b = input.read()
            if (b >= 0 && --left < 0) throw Bad("The file is too big to be a ski day.")
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = input.read(b, off, len)
            if (n > 0) { left -= n; if (left < 0) throw Bad("The file is too big to be a ski day.") }
            return n
        }
        override fun close() = input.close()
    }
}
