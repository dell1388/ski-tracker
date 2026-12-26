package dev.skitracker.core

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DayArchiveTest {
    private val dir = File.createTempFile("arch", "").also { it.delete(); it.mkdirs() }
    @AfterTest fun clean() { dir.deleteRecursively() }
    private val src = File(dir, "sessions").apply { mkdirs() }

    private fun put(path: String, text: String) = File(src, path).run { parentFile.mkdirs(); writeText(text) }
    private fun noise(n: Int, seed: Int) = kotlin.random.Random(seed).let { r -> buildString { repeat(n / 10) { append(r.nextInt(100_000_000, 999_999_999)).append('\n') } } }
    private fun tree(d: File) = d.walk().filter { it.isFile }.associate { it.relativeTo(d).path to it.readText() }

    @Test fun roundTrip() {
        put("100/gps.csv", noise(20_000, 1)); put("100/motion.csv", noise(20_000, 2)); put("100/edits.txt", "trim 1 2")
        put("100/part-150/gps.csv", noise(5_000, 3)); put("100/part-150/raw.bin.gz", "RAW"); put("100/raw-170.bin.gz", "RAW"); put("100/pistes.json", "{}")
        put("200/gps.csv", "h\n1\n"); put("200/zone.txt", "America/Denver"); put("300/gps.csv", "x"); put("300/demo", "made up")
        val zip = File(dir, "days.zip")
        assertEquals(2, DayArchive.pack(src, zip, 1_000_000))
        val back = File(dir, "back").apply { mkdirs() }
        File(back, "200").mkdirs(); File(back, "200/gps.csv").writeText("mine")
        DayArchive.unpack(zip.inputStream(), back)
        val want = tree(src).filterKeys { !it.contains("raw") && !it.startsWith("300") && !it.contains("pistes") } + ("200/gps.csv" to "mine")
        assertEquals(want, tree(back))
    }

    @Test fun staysUnderTheLimitNewestFirstAndWithoutTurnDataBeforeWithoutDays() {
        for (d in 101..140) { put("$d/gps.csv", noise(30_000, d)); put("$d/motion.csv", noise(30_000, d + 500)) }
        val zip = File(dir, "days.zip")
        for (max in listOf(50_000L, 300_000L, 700_000L, 5_000_000L)) {
            val n = DayArchive.pack(src, zip, max)
            assertTrue(zip.length() <= max, "${zip.length()} of $max")
            val back = File(dir, "b$max"); DayArchive.unpack(zip.inputStream(), back)
            val days = back.list()!!.sorted()
            assertEquals(((141 - n)..140).map { "$it" }, days)
            val turns = days.filter { File(back, "$it/motion.csv").exists() }
            if (n < 40) assertTrue(turns.size < 3) else assertEquals(days.takeLast(turns.size), turns)
        }
        assertEquals(40, DayArchive.pack(src, zip, 5_000_000L))
        assertEquals(0, DayArchive.pack(File(dir, "nothing"), zip, 1000))
        assertEquals(0, DayArchive.unpack(zip.inputStream(), File(dir, "e")))
    }

    @Test fun nothingLandsOutside() {
        val zip = File(dir, "bad.zip")
        ZipOutputStream(zip.outputStream()).use { z -> z.putNextEntry(ZipEntry("../out.txt")); z.write(1); z.closeEntry() }
        DayArchive.unpack(zip.inputStream(), File(dir, "in").apply { mkdirs() })
        assertFalse(File(dir, "out.txt").exists())
    }
}
