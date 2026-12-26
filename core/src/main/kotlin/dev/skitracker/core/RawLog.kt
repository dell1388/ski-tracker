package dev.skitracker.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Compact raw sensor log (raw.bin.gz) for tuning detectors offline.
 *
 * gzip of big-endian records after an 8-byte header ("SKRW", version int):
 *   type u8, t_us i64 (epoch microseconds), then
 *   1 ACCEL    x,y,z f32 (m/s², gravity included)
 *   2 GYRO     x,y,z f32 (rad/s)
 *   3 PRESSURE hPa f32
 *   4 GPS      lat,lon f64; alt,speed,acc,vacc,bearing f32 (NaN = unknown)
 * A file cut short by a crash reads fine up to the last whole record.
 */
object RawLog {
    const val MAGIC = 0x534B5257 // "SKRW"
    const val VERSION = 1
    const val ACCEL: Int = 1
    const val GYRO: Int = 2
    const val PRESSURE: Int = 3
    const val GPS: Int = 4

    sealed interface Record { val tUs: Long }
    data class Vec(val type: Int, override val tUs: Long, val x: Float, val y: Float, val z: Float) : Record
    data class Pressure(override val tUs: Long, val hPa: Float) : Record
    data class Gps(
        override val tUs: Long, val lat: Double, val lon: Double,
        val alt: Float, val speed: Float, val acc: Float, val vacc: Float, val bearing: Float,
    ) : Record

    class Writer(out: OutputStream) : Closeable {
        // syncFlush so flush() makes everything so far readable.
        private val d = DataOutputStream(BufferedOutputStream(GZIPOutputStream(out, 65_536, true), 65_536))

        init {
            d.writeInt(MAGIC)
            d.writeInt(VERSION)
        }

        fun vec(type: Int, tUs: Long, x: Float, y: Float, z: Float) {
            d.writeByte(type); d.writeLong(tUs); d.writeFloat(x); d.writeFloat(y); d.writeFloat(z)
        }

        fun pressure(tUs: Long, hPa: Float) {
            d.writeByte(PRESSURE); d.writeLong(tUs); d.writeFloat(hPa)
        }

        fun gps(tUs: Long, lat: Double, lon: Double, alt: Float, speed: Float, acc: Float, vacc: Float, bearing: Float) {
            d.writeByte(GPS); d.writeLong(tUs); d.writeDouble(lat); d.writeDouble(lon)
            d.writeFloat(alt); d.writeFloat(speed); d.writeFloat(acc); d.writeFloat(vacc); d.writeFloat(bearing)
        }

        fun flush() = d.flush()
        override fun close() = d.close()
    }

    /** Reads all whole records; stops quietly at a truncated end. */
    fun read(input: InputStream): List<Record> = ArrayList<Record>().also { out -> each(input) { out += it } }

    /** Hands over one record at a time: a whole day of them doesn't fit in a phone's memory. */
    fun each(input: InputStream, use: (Record) -> Unit) {
        val d = DataInputStream(BufferedInputStream(GZIPInputStream(input), 65_536))
        d.use {
            require(d.readInt() == MAGIC) { "Not a raw ski log" }
            val v = d.readInt()
            require(v == VERSION) { "Unsupported raw log version $v" }
            try {
                while (true) {
                    val type = d.read()
                    if (type < 0) break
                    val t = d.readLong()
                    val r = when (type) {
                        ACCEL, GYRO -> Vec(type, t, d.readFloat(), d.readFloat(), d.readFloat())
                        PRESSURE -> Pressure(t, d.readFloat())
                        GPS -> Gps(t, d.readDouble(), d.readDouble(), d.readFloat(), d.readFloat(), d.readFloat(), d.readFloat(), d.readFloat())
                        else -> error("Unknown record type $type")
                    }
                    use(r)
                }
            } catch (_: EOFException) {
                // truncated tail (gzip or record): keep what we have
            } catch (_: java.util.zip.ZipException) {
            }
        }
    }
}
