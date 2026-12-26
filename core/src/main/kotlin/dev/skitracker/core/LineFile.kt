package dev.skitracker.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * A recording file that only ever holds whole lines and never throws. Lines wait in memory until
 * [flush]; if the phone is full they stay there and the next flush tries again, so nothing is lost
 * once there's room. Not thread-safe.
 */
class LineFile(private val file: File, header: String) {
    /** Storage, so a test can play a full phone. */
    interface Store { fun write(at: Long, b: ByteArray); fun cut(length: Long); fun close() }

    internal var open: (File) -> Store = ::Disk
    private var store: Store? = null
    private val waiting = ByteArrayOutputStream()
    /** Bytes known to be in the file. */
    private var good = 0L

    /** True while lines can't be written. */
    var failing = false
        private set
    val waitingBytes: Int get() = waiting.size()
    private var closed = false

    init { add(header) }

    fun line(s: String) {
        if (closed) return
        add(s)
        // While failing, only the regular flush tries: not every line of a full phone.
        if (!failing && waiting.size() >= CHUNK) flush()
    }

    private fun add(s: String) { waiting.write(s.toByteArray()); waiting.write('\n'.code) }

    /** Writes what's waiting. True if everything is in the file. */
    fun flush(): Boolean {
        if (waiting.size() == 0) return !failing
        try {
            val s = store ?: run { file.parentFile?.mkdirs(); open(file).also { store = it } }
            val b = waiting.toByteArray()
            s.write(good, b)
            good += b.size
            waiting.reset()
            failing = false
        } catch (_: IOException) {
            failing = true
            // Half a line is worse than none.
            runCatching { store?.cut(good) }
        }
        return !failing
    }

    /** True if everything was saved; if not, the file stays open for another try. */
    fun close(): Boolean {
        if (!flush()) return false
        runCatching { store?.close() }
        store = null
        closed = true
        return true
    }

    private class Disk(f: File) : Store {
        private val raf = RandomAccessFile(f, "rw").also { it.setLength(0) }
        override fun write(at: Long, b: ByteArray) { raf.seek(at); raf.write(b) }
        override fun cut(length: Long) = raf.setLength(length)
        override fun close() = raf.close()
    }

    private companion object { const val CHUNK = 8192 }
}

/** Replaces small files whole: the old one stays as it was until the new one is safely written. */
object SafeFile {
    /** Throws if there's no room, with the old file untouched. */
    fun write(f: File, bytes: ByteArray) {
        val tmp = File(f.path + ".tmp")
        try {
            f.parentFile?.mkdirs()
            java.io.FileOutputStream(tmp).use { it.write(bytes); runCatching { it.fd.sync() } }
            if (!tmp.renameTo(f)) throw IOException("Can't replace ${f.name}")
        } finally {
            tmp.delete()
        }
    }

    fun write(f: File, text: String) = write(f, text.toByteArray())
}
