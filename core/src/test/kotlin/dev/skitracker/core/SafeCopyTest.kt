package dev.skitracker.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SafeCopyTest {

    private open class Mem : SafeCopy.Target {
        val bytes = ByteArrayOutputStream()
        @Volatile var syncs = 0
        @Volatile var closed = false
        override fun write(b: ByteArray) = bytes.write(b)
        override fun sync() { syncs++ }
        override fun close() { closed = true }
    }

    /** A raw log of [n] samples into [out], flushed every 100, as the recorder does. */
    private fun log(out: OutputStream, n: Int = 5_000, each: (Int) -> Unit = {}): RawLog.Writer {
        val w = RawLog.Writer(out)
        for (i in 0 until n) {
            w.vec(RawLog.ACCEL, 1_766_000_000_000_000L + i * 20_000L, i * 0.013f, -i * 0.7f, 9.8f)
            if (i % 100 == 99) { w.flush(); each(i) }
        }
        return w
    }

    private fun count(b: ByteArrayOutputStream) = RawLog.read(ByteArrayInputStream(b.toByteArray())).size

    @Test
    fun copyIsTheSameFile() {
        val own = ByteArrayOutputStream()
        val t = Mem()
        val copy = SafeCopy(syncEveryMs = 0) { t }
        log(TeeStream(own, copy)).close()
        assertTrue(copy.awaitEnd(5_000))
        assertContentEquals(own.toByteArray(), t.bytes.toByteArray())
        assertEquals(5_000, count(t.bytes))
        assertTrue(t.closed && t.syncs > 1 && copy.whole)
        assertFalse(copy.active)
    }

    @Test
    fun copyIsReadableWithoutAStop() {
        val t = Mem()
        val copy = SafeCopy { t }
        log(TeeStream(ByteArrayOutputStream(), copy)) // never closed, as when killed
        val end = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < end && count0(t.bytes) < 5_000) Thread.sleep(20)
        assertEquals(5_000, count(t.bytes))
    }

    private fun count0(b: ByteArrayOutputStream) = if (b.size() < 20) 0 else count(b)

    @Test
    fun brokenCopyLeavesTheRecordingWhole() {
        val broken = listOf<() -> SafeCopy.Target>(
            { throw IOException("no folder") },
            { throw IllegalStateException("provider down") },
            { object : Mem() { override fun write(b: ByteArray) = throw IOException("full") } },
            { object : Mem() { override fun sync() = throw IOException("gone") } },
            { object : Mem() { override fun hasRoom() = false } },
        )
        broken.forEachIndexed { i, open ->
            val own = ByteArrayOutputStream()
            val copy = SafeCopy(syncEveryMs = 0, open = open)
            log(TeeStream(own, copy)) { Thread.sleep(1) }.close()
            assertTrue(copy.awaitEnd(5_000) && !copy.whole, "case $i")
            assertEquals(5_000, count(own), "case $i")
        }
    }

    @Test
    fun stuckCopyNeverHoldsUpTheRecording() {
        val gate = CountDownLatch(1)
        val t = object : Mem() {
            override fun write(b: ByteArray) { gate.await(); super.write(b) }
        }
        val own = ByteArrayOutputStream()
        val copy = SafeCopy(capacity = 8) { t }
        val start = System.nanoTime()
        log(TeeStream(own, copy)).close()
        assertTrue((System.nanoTime() - start) / 1e9 < 5)
        assertEquals(5_000, count(own))
        // Once unstuck, what had been queued still lands and reads back.
        gate.countDown()
        assertTrue(copy.awaitEnd(5_000))
        assertTrue(count(t.bytes) in 100..4_999 && !copy.whole)
    }

    @Test
    fun copyOutlivesTheAppsOwnFile() {
        val t = Mem()
        val copy = SafeCopy { t }
        val dead = object : OutputStream() { override fun write(b: Int) = throw IOException("bad") }
        log(TeeStream(dead, copy)).close()
        assertTrue(copy.awaitEnd(5_000))
        assertEquals(5_000, count(t.bytes))
    }
}
