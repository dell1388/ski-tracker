package dev.skitracker.core

import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * As many days as fit in a small backup, packed into one file. What a day can't do without goes in
 * first, for every day from the newest back; the turn data, which is bigger, only then. Raw logs stay out.
 */
object DayArchive {
    private val FIRST = listOf("gps.csv", "baro.csv", "jumps.csv", "edits.txt", "zone.txt", "conditions.txt")
    private val THEN = listOf("motion.csv", "motion-raw.csv")

    /** Packs days from [sessions] into [out], never larger than [maxBytes]. Returns how many days are in it. */
    fun pack(sessions: File, out: File, maxBytes: Long): Int {
        val days = sessions.listFiles { f -> f.isDirectory && !File(f, "demo").exists() }.orEmpty().sortedByDescending { it.name }
        var packed = 0
        val counter = Counter(out.outputStream().buffered(65_536))
        ZipOutputStream(counter).use { z ->
            var overhead = 0L
            /** Adds all of [files] or none; false once there's no room. */
            fun add(files: List<File>): Boolean {
                if (files.isEmpty()) return true
                // Packed one by one to know the size before it's in the file.
                val ready = files.map { f -> Triple(f.relativeTo(sessions).invariantSeparatorsPath, deflated(f), f.length()) }
                val more = ready.sumOf { it.second.toLong() }
                val names = ready.sumOf { it.first.length * 2L + 200 }
                if (counter.n + more + overhead + names > maxBytes) return false
                for (f in files) {
                    z.putNextEntry(ZipEntry(f.relativeTo(sessions).invariantSeparatorsPath).also { it.time = f.lastModified() })
                    f.inputStream().use { it.copyTo(z, 65_536) }
                    z.closeEntry()
                }
                z.flush()
                overhead += names
                return true
            }
            fun parts(d: File) = listOf(d) + d.listFiles { f -> f.isDirectory && f.name.startsWith("part-") }.orEmpty().sorted()
            val kept = days.takeWhile { d -> add(parts(d).flatMap { p -> FIRST.map { File(p, it) } }.filter { it.isFile }) }
            packed = kept.size
            kept.takeWhile { d -> add(parts(d).flatMap { p -> THEN.map { File(p, it) } }.filter { it.isFile }) }
            // A zip needs something in it.
            if (packed == 0) { z.putNextEntry(ZipEntry("empty")); z.closeEntry() }
        }
        return packed
    }

    private fun deflated(f: File): Int {
        val c = Counter(object : java.io.OutputStream() { override fun write(b: Int) = Unit; override fun write(b: ByteArray, off: Int, len: Int) = Unit })
        java.util.zip.DeflaterOutputStream(c, java.util.zip.Deflater(java.util.zip.Deflater.DEFAULT_COMPRESSION, true)).use { o -> f.inputStream().use { it.copyTo(o, 65_536) } }
        return c.n.toInt()
    }

    /** Puts the days back into [sessions]. A file that's already there is left alone. Returns how many files came back. */
    fun unpack(input: InputStream, sessions: File): Int {
        var n = 0
        ZipInputStream(input.buffered(65_536)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val f = File(sessions, e.name)
                // Only ever into the days' own folder.
                if (e.isDirectory || e.name == "empty" || !f.canonicalPath.startsWith(sessions.canonicalPath + File.separator) || f.exists()) continue
                f.parentFile!!.mkdirs()
                val tmp = File(f.path + ".tmp")
                tmp.outputStream().use { z.copyTo(it, 65_536) }
                if (e.time > 0) tmp.setLastModified(e.time)
                if (tmp.renameTo(f)) n++ else tmp.delete()
            }
        }
        return n
    }

    private class Counter(private val out: java.io.OutputStream) : java.io.OutputStream() {
        var n = 0L
        override fun write(b: Int) { out.write(b); n++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); n += len }
        override fun flush() = out.flush()
        override fun close() = out.close()
    }
}
