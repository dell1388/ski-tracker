package dev.skitracker.core

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Writes the same bytes to every sink. A sink that fails is dropped; only losing them all is an error. */
class TeeStream(vararg sinks: OutputStream) : OutputStream() {
    private val alive = sinks.toMutableList()

    private inline fun each(block: (OutputStream) -> Unit) {
        val it = alive.iterator()
        while (it.hasNext()) {
            val s = it.next()
            try {
                block(s)
            } catch (_: Exception) {
                runCatching { s.close() }
                it.remove()
            }
        }
        if (alive.isEmpty()) throw IOException("No copy left to write to")
    }

    override fun write(b: Int) = write(byteArrayOf(b.toByte()))
    override fun write(b: ByteArray, off: Int, len: Int) = each { it.write(b, off, len) }
    override fun flush() = each { it.flush() }
    override fun close() {
        alive.forEach { runCatching { it.close() } }
        alive.clear()
    }
}

/**
 * A second copy of a file, written on its own thread so that a slow or broken target can never
 * hold up the caller: [write] only queues. If the target fails, runs out of room or falls too far
 * behind, the copy ends (what it holds stays readable) and [write] starts throwing.
 */
class SafeCopy(
    private val syncEveryMs: Long = 30_000,
    capacity: Int = 256,
    private val open: () -> Target,
) : OutputStream() {

    interface Target : Closeable {
        fun write(b: ByteArray)
        /** Force what's written onto the storage chip, so a dead battery can't lose it. */
        fun sync()
        fun hasRoom(): Boolean = true
    }

    private val queue = ArrayBlockingQueue<ByteArray>(capacity)
    @Volatile private var closing = false
    @Volatile private var ended = false

    /** True while the copy is open and taking data. */
    @Volatile var active = false
        private set

    /** True once everything written has reached the target and it was closed. */
    @Volatile var whole = false
        private set
    @Volatile private var dropped = false

    private val thread = Thread(::run, "safe-copy").apply { isDaemon = true; start() }

    private fun run() {
        var target: Target? = null
        try {
            target = open()
            active = true
            var synced = System.nanoTime()
            while (true) {
                // Data arrives every few seconds; a long wait keeps this thread asleep in between.
                val b = queue.poll(if (closing) 0 else 5_000, TimeUnit.MILLISECONDS)
                if (b != null && b.isNotEmpty()) target.write(b) else if (closing && queue.isEmpty()) break
                if (System.nanoTime() - synced >= syncEveryMs * 1_000_000) {
                    target.sync()
                    if (!target.hasRoom()) { dropped = true; break }
                    synced = System.nanoTime()
                }
            }
            target.sync()
            whole = !dropped
        } catch (_: Throwable) {
            // Only the copy ends here; the caller finds out on its next write.
        } finally {
            ended = true
            active = false
            queue.clear()
            runCatching { target?.close() }
        }
    }

    override fun write(b: Int) = write(byteArrayOf(b.toByte()))
    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len == 0) return
        if (ended || closing) throw IOException("Copy ended")
        if (!queue.offer(b.copyOfRange(off, off + len))) {
            // A gap would spoil the rest of the file, so stop instead: what's queued still lands.
            dropped = true
            closing = true
            throw IOException("Copy fell behind")
        }
    }

    /** Lets the queue drain in the background. */
    override fun close() {
        closing = true
        queue.offer(WAKE)
    }

    fun awaitEnd(ms: Long): Boolean {
        thread.join(ms)
        return !thread.isAlive
    }

    private companion object { val WAKE = ByteArray(0) }
}
