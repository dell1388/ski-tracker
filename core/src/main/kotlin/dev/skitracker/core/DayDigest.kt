package dev.skitracker.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** What the lists show about a run that would otherwise need the day's full track and turns. */
data class RunExtras(val steepestDeg: Double, val turns: Int, val turnG: Double)

/**
 * The part of a day that the season pages need, small enough to hold for every day at once: its
 * [DayRecord] has the legs and segments but no track. The points of its runs stay on the phone's
 * storage and are read one day at a time ([DayRecord.withTrack]), so a season's memory use doesn't
 * grow with the length of its days.
 */
class DayDigest(
    /** One per run, in order. */
    val runs: List<RunExtras>,
    /** Around every point of every run; null for a day without runs. */
    val box: Overpass.BBox?,
    /** Where the day's first run began. */
    val first: LiftPoint?,
    /** Trips down each trail and up each lift, in order. */
    val passes: List<Pass>,
    private val points: () -> List<TrackPoint>,
) {
    /** Every point of every run, in order, as recorded. Reads from storage. */
    fun track(): List<TrackPoint> = points()

    companion object {
        private const val MAGIC = 0x46424432 // "FBD2"

        /** Works the digest out of a whole day. [points] fetches its points again when asked; without it they stay in memory. */
        fun of(d: DayRecord, points: (() -> List<TrackPoint>)? = null): DayRecord {
            val track = runTrack(d.summary)
            return slim(d, d.summary, extras(d), track, points ?: { track })
        }

        private fun runTrack(s: SessionSummary): List<TrackPoint> {
            val runs = s.runs.sortedBy { it.startMs }
            var k = 0
            return s.track.filter { p ->
                while (k < runs.size && runs[k].endMs < p.tMs) k++
                k < runs.size && p.tMs >= runs[k].startMs
            }
        }

        private fun extras(d: DayRecord) = RunQuery.fromDay(d).map { RunExtras(it.steepestDeg, it.turns, it.turnG) }

        private fun slim(d: DayRecord, s: SessionSummary, extras: List<RunExtras>, track: List<TrackPoint>, points: () -> List<TrackPoint>): DayRecord {
            val box = if (track.isEmpty()) null else Overpass.BBox(track.minOf { it.lat }, track.minOf { it.lon }, track.maxOf { it.lat }, track.maxOf { it.lon })
            val first = s.runs.firstOrNull()?.let { r -> track.firstOrNull { it.tMs >= r.startMs } }?.let { LiftPoint(it.lat, it.lon) }
            return DayRecord(d.id, light(s), d.trails, d.area, d.zone, DayDigest(extras, box, first, Averages.passes(d), points))
        }

        /** [s] without its track, its segments worked out while the track is there. */
        private fun light(s: SessionSummary) =
            SessionSummary(s.startMs, s.endMs, s.legs, emptyList(), s.altitudeSource, pauses = s.pauses, spans = Timeline.of(s))

        /** Saves [d]'s digest. [key] names what it was made from; [read] refuses it for anything else. */
        fun write(f: File, key: String, d: DayRecord) {
            val s = d.summary
            val track = d.digest?.track() ?: runTrack(s)
            val extras = d.digest?.runs ?: extras(d)
            val slim = if (d.digest != null) d else slim(d, s, extras, track) { track }
            val head = java.io.ByteArrayOutputStream()
            DataOutputStream(head).run {
                text(key)
                writeLong(s.startMs); writeLong(s.endMs); writeByte(s.altitudeSource.ordinal)
                writeInt(s.legs.size)
                for (l in s.legs) {
                    writeByte(l.type.ordinal); writeLong(l.startMs); writeLong(l.endMs)
                    writeDouble(l.startAltM); writeDouble(l.endAltM); writeDouble(l.distanceM)
                    writeDouble(l.maxSpeedMps); writeDouble(l.movingS); writeDouble(l.waitS)
                    writeInt(l.jumps.size)
                    for (j in l.jumps) { writeLong(j.takeoffMs); writeLong(j.landMs); writeDouble(j.landingG) }
                }
                writeInt(s.pauses.size)
                for (p in s.pauses) { writeLong(p.first); writeLong(p.last) }
                val spans = slim.summary.spans.orEmpty()
                writeInt(spans.size)
                for (sp in spans) { writeByte(sp.activity.ordinal); writeLong(sp.startMs); writeLong(sp.endMs) }
                writeInt(d.trails?.size ?: -1)
                for (t in d.trails.orEmpty()) {
                    writeInt(t?.segments?.size ?: -1)
                    if (t == null) continue
                    writeDouble(t.coverage)
                    for (g in t.segments) { text(g.name); text(g.detail); writeLong(g.startMs); writeLong(g.endMs) }
                }
                text(d.area)
                writeInt(extras.size)
                for (x in extras) { writeDouble(x.steepestDeg); writeInt(x.turns); writeDouble(x.turnG) }
                val dg = slim.digest!!
                writeBoolean(dg.box != null)
                dg.box?.let { writeDouble(it.south); writeDouble(it.west); writeDouble(it.north); writeDouble(it.east) }
                writeBoolean(dg.first != null)
                dg.first?.let { writeDouble(it.lat); writeDouble(it.lon) }
                writeInt(dg.passes.size)
                for (p in dg.passes) {
                    writeByte(p.kind.ordinal); text(p.name); text(p.detail); writeInt(p.no); writeLong(p.startMs)
                    for (v in listOf(p.timeS, p.distanceM, p.movingS, p.topSpeedMps, p.heightM, p.midAltM, p.waitS)) writeDouble(v)
                }
            }
            val tmp = File(f.path + ".tmp")
            try {
                f.parentFile?.mkdirs()
                DataOutputStream(tmp.outputStream().buffered(65_536)).use { o ->
                    o.writeInt(MAGIC); o.writeInt(head.size()); head.writeTo(o)
                    o.writeInt(track.size)
                    for (p in track) {
                        // Positions are recorded to 7 decimals, so this keeps them exactly.
                        o.writeInt((p.tMs - s.startMs).toInt())
                        o.writeInt(Math.round(p.lat * 1e7).toInt()); o.writeInt(Math.round(p.lon * 1e7).toInt())
                        o.writeFloat(p.altM.toFloat()); o.writeFloat(p.speedMps.toFloat())
                    }
                }
                if (!tmp.renameTo(f)) throw IOException("Can't save ${f.name}")
            } finally {
                tmp.delete()
            }
        }

        /**
         * The saved digest of day [id], or null if it's missing, damaged or was made from something other
         * than [key]. [whole] is the way back to the points if the file goes away later.
         */
        fun read(f: File, id: String, key: String, whole: () -> List<TrackPoint>): DayRecord? = runCatching {
            if (!f.exists()) return null
            DataInputStream(f.inputStream().buffered(65_536)).use { i ->
                if (i.readInt() != MAGIC) return null
                i.readInt()
                if (i.text() != key) return null
                val start = i.readLong(); val end = i.readLong(); val source = AltitudeSource.entries[i.readByte().toInt()]
                val legs = List(i.count()) {
                    val type = LegType.entries[i.readByte().toInt()]
                    val a = i.readLong(); val b = i.readLong()
                    val v = DoubleArray(6) { i.readDouble() }
                    Leg(type, a, b, v[0], v[1], v[2], v[3], v[4], List(i.count()) { Jump(i.readLong(), i.readLong(), i.readDouble()) }, v[5])
                }
                val pauses = List(i.count()) { i.readLong()..i.readLong() }
                val spans = List(i.count()) { Span(Activity.entries[i.readByte().toInt()], i.readLong(), i.readLong()) }
                val nt = i.readInt()
                val trails = if (nt < 0) null else List(nt) {
                    val n = i.readInt()
                    if (n < 0) null else i.readDouble().let { cov -> LegTrails(List(n) { TrailSegment(i.text()!!, i.text(), i.readLong(), i.readLong()) }, cov) }
                }
                val area = i.text()
                val extras = List(i.count()) { RunExtras(i.readDouble(), i.readInt(), i.readDouble()) }
                val box = if (i.readBoolean()) Overpass.BBox(i.readDouble(), i.readDouble(), i.readDouble(), i.readDouble()) else null
                val first = if (i.readBoolean()) LiftPoint(i.readDouble(), i.readDouble()) else null
                val passes = List(i.count()) {
                    val kind = PisteKind.entries[i.readByte().toInt()]
                    val name = i.text()!!; val detail = i.text(); val no = i.readInt(); val at = i.readLong()
                    val v = DoubleArray(7) { i.readDouble() }
                    Pass(kind, name, detail, no, at, v[0], v[1], v[2], v[3], v[4], v[5], v[6])
                }
                val s = SessionSummary(start, end, legs, emptyList(), source, pauses = pauses, spans = spans)
                DayRecord(id, s, trails, area, null, DayDigest(extras, box, first, passes) { points(f, start) ?: whole() })
            }
        }.getOrNull()

        private fun points(f: File, startMs: Long): List<TrackPoint>? = runCatching {
            DataInputStream(f.inputStream().buffered(65_536)).use { i ->
                if (i.readInt() != MAGIC) return null
                var skip = i.readInt()
                while (skip > 0) skip -= i.skipBytes(skip).also { if (it <= 0) return null }
                List(i.count()) {
                    TrackPoint(startMs + i.readInt(), i.readInt() / 1e7, i.readInt() / 1e7, i.readFloat().toDouble(), i.readFloat().toDouble())
                }
            }
        }.getOrNull()

        private fun DataInputStream.count(): Int = readInt().also { if (it < 0) throw IOException("Damaged") }
        private fun DataOutputStream.text(s: String?) {
            val b = s?.toByteArray()
            writeInt(b?.size ?: -1)
            if (b != null) write(b)
        }
        private fun DataInputStream.text(): String? {
            val n = readInt()
            if (n < 0) return null
            if (n > 1_000_000) throw IOException("Damaged")
            return ByteArray(n).also { readFully(it) }.toString(Charsets.UTF_8)
        }
    }
}

/** Holds the last few values worked out from a big day, so a page can redraw without keeping every day. */
class LastOnes<V : Any>(private val keep: Int) {
    private val list = AtomicReference<List<Pair<String, V>>>(emptyList())
    operator fun get(k: String): V? = list.get().firstOrNull { it.first == k }?.second
    operator fun set(k: String, v: V) { list.updateAndGet { l -> (listOf(k to v) + l.filter { it.first != k }).take(keep) } }
    fun remove(k: String) { list.updateAndGet { l -> l.filter { it.first != k } } }
}
