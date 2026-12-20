package dev.skitracker.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RawLogTest {

    private fun sample(): ByteArray {
        val bytes = ByteArrayOutputStream()
        RawLog.Writer(bytes).use { w ->
            for (i in 0 until 500) {
                val t = 1_766_000_000_000_000L + i * 20_000L
                w.vec(RawLog.ACCEL, t, 0.1f, 0.2f, 9.8f)
                w.vec(RawLog.GYRO, t + 1, 0.01f, -0.02f, 0.03f)
                if (i % 10 == 0) w.pressure(t, 712.5f)
                if (i % 50 == 0) w.gps(t, 39.6, -106.0, 2800f, 12.5f, 4f, Float.NaN, 180f)
            }
        }
        return bytes.toByteArray()
    }

    @Test
    fun roundTrip() {
        val recs = RawLog.read(ByteArrayInputStream(sample()))
        assertEquals(500 * 2 + 50 + 10, recs.size)
        val first = recs[0] as RawLog.Vec
        assertEquals(RawLog.ACCEL, first.type)
        assertEquals(9.8f, first.z)
        val gps = recs.filterIsInstance<RawLog.Gps>()
        assertEquals(10, gps.size)
        assertEquals(39.6, gps[0].lat)
        assertTrue(gps[0].vacc.isNaN())
        assertEquals(712.5f, recs.filterIsInstance<RawLog.Pressure>()[0].hPa)
    }

    @Test
    fun truncatedFileKeepsWholeRecords() {
        val full = sample()
        val cut = full.copyOf(full.size * 2 / 3)
        val recs = RawLog.read(ByteArrayInputStream(cut))
        assertTrue(recs.isNotEmpty() && recs.size < 1060, "read ${recs.size}")
    }

    @Test
    fun flushMakesDataReadableWhileOpen() {
        val bytes = ByteArrayOutputStream()
        val w = RawLog.Writer(bytes)
        w.pressure(1L, 700f)
        w.flush()
        assertEquals(1, RawLog.read(ByteArrayInputStream(bytes.toByteArray())).size)
        w.close()
    }
}
