package dev.skitracker.core

import java.io.File
import java.io.IOException
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FilesTest {
    private val dir = File.createTempFile("frost", "").also { it.delete(); it.mkdirs() }
    @AfterTest fun clean() { dir.deleteRecursively() }

    /** A phone with [room] bytes left, writing part of what doesn't fit, as a real one does. */
    private class Phone(var room: Long) {
        fun open(f: File) = object : LineFile.Store {
            val raf = java.io.RandomAccessFile(f, "rw").also { it.setLength(0) }
            override fun write(at: Long, b: ByteArray) {
                raf.seek(at)
                val n = minOf(b.size.toLong(), room).toInt()
                raf.write(b, 0, n); room -= n
                if (n < b.size) throw IOException("ENOSPC")
            }
            override fun cut(length: Long) { room += raf.length() - length; raf.setLength(length) }
            override fun close() = raf.close()
        }
    }

    @Test fun aFullPhoneLosesNothing() {
        val f = File(dir, "a/gps.csv"); val p = Phone(5_000)
        val out = LineFile(f, "head").also { it.open = p::open }
        val want = StringBuilder("head\n"); val rnd = Random(1)
        for (i in 0 until 3000) {
            val l = "$i," + "x".repeat(rnd.nextInt(40)); out.line(l); want.append(l).append('\n')
            if (i % 50 == 0) {
                out.flush()
                val t = f.readText()
                assertTrue(want.startsWith(t) && (t.isEmpty() || t.endsWith("\n")), "whole lines only, at $i")
            }
            if (i == 1500) { assertTrue(out.failing && out.waitingBytes > 0); assertFalse(out.close()) }
            if (i == 2000) p.room = 10_000_000
        }
        assertTrue(out.close()); assertFalse(out.failing)
        assertEquals(want.toString(), f.readText())
    }

    @Test fun aFileThatCantBeMadeYetIsMadeLater() {
        val f = File(dir, "b.csv"); var ok = false
        val p = Phone(1_000_000)
        val out = LineFile(f, "h").also { it.open = { x -> if (ok) p.open(x) else throw java.io.FileNotFoundException("ENOSPC") } }
        out.line("1"); assertFalse(out.flush()); assertFalse(f.exists())
        ok = true; out.line("2"); assertTrue(out.flush()); assertEquals("h\n1\n2\n", f.readText())
    }

    @Test fun smallFilesAreReplacedWhole() {
        val f = File(dir, "edits.txt"); SafeFile.write(f, "one")
        File(f.path + ".tmp").mkdirs() // can't be written
        assertFailsWith<IOException> { SafeFile.write(f, "two") }
        assertEquals("one", f.readText())
        SafeFile.write(f, "three"); assertEquals("three", f.readText())
    }

    @Test fun aCutLastBarometerLineAddsNoLift() {
        val day = DemoData.generateDay(1_766_757_600_000L, 3)
        val f = File(dir, SessionCsvNames.BARO)
        val text = SessionCsv.BARO_HEADER + "\n" + day.baro.joinToString("") { SessionCsv.baroLine(it) + "\n" }
        f.writeText(text)
        val whole = SkiAnalyzer.analyze(day.gps, SessionCsv.read(f, SessionCsv::parseBaro), day.jumps)
        assertEquals(day.baro.size, SessionCsv.read(f, SessionCsv::parseBaro).size)
        val last = text.trimEnd().lastIndexOf('\n') + 1
        for (cut in last + 1 until text.length) {
            f.writeText(text.substring(0, cut))
            val s = SkiAnalyzer.analyze(day.gps, SessionCsv.read(f, SessionCsv::parseBaro), day.jumps)
            assertEquals(whole.liftCount, s.liftCount, "cut at ${text.substring(last, cut)}")
            assertTrue(s.maxAltM - whole.maxAltM < 5, "peak ${s.maxAltM}")
        }
        // Nonsense in the middle goes too.
        f.writeText(text.replaceFirst(Regex("\n(\\d+),\\d+\\.\\d+\n"), "\n$1,71\n"))
        assertEquals(day.baro.size - 1, SessionCsv.read(f, SessionCsv::parseBaro).size)
        f.writeText(""); assertTrue(SessionCsv.read(f, SessionCsv::parseBaro).isEmpty())
    }
    private object SessionCsvNames { const val BARO = "baro.csv" }
}
