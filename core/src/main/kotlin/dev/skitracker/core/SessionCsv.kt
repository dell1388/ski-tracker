package dev.skitracker.core

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

/**
 * Plain-CSV recording format, one file per stream, so a session can be re-analysed later
 * with better algorithms (or opened in a spreadsheet).
 *
 *  gps.csv:   t_ms,lat,lon,alt_m,speed_mps,acc_m,vacc_m
 *  baro.csv:  t_ms,hpa
 *  jumps.csv: takeoff_ms,land_ms,landing_g
 *  motion.csv: t_ms,yaw_dps,load_g,peak_g (5 Hz, see MotionProcessor)
 */
object SessionCsv {
    const val GPS_HEADER = "t_ms,lat,lon,alt_m,speed_mps,acc_m,vacc_m"
    const val BARO_HEADER = "t_ms,hpa"
    const val JUMPS_HEADER = "takeoff_ms,land_ms,landing_g"

    fun gpsLine(f: GpsFix): String = String.format(
        Locale.US, "%d,%.7f,%.7f,%s,%.2f,%.1f,%.1f",
        f.tMs, f.lat, f.lon, if (f.altM.isNaN()) "" else "%.1f".format(Locale.US, f.altM),
        f.speedMps, f.accuracyM, f.vAccuracyM,
    )

    fun baroLine(p: PressureSample): String = String.format(Locale.US, "%d,%.3f", p.tMs, p.hPa)

    fun jumpLine(j: Jump): String = String.format(Locale.US, "%d,%d,%.2f", j.takeoffMs, j.landMs, j.landingG)

    fun parseGps(lines: Sequence<String>): List<GpsFix> = rows(lines).mapNotNull { c ->
        if (c.size < 7) return@mapNotNull null
        GpsFix(
            c[0].toLongOrNull() ?: return@mapNotNull null,
            c[1].toDoubleOrNull() ?: return@mapNotNull null,
            c[2].toDoubleOrNull() ?: return@mapNotNull null,
            c[3].toDoubleOrNull() ?: Double.NaN,
            c[4].toDoubleOrNull() ?: -1.0,
            c[5].toDoubleOrNull() ?: -1.0,
            c[6].toDoubleOrNull() ?: -1.0,
        )
    }.toList()

    fun parseBaro(lines: Sequence<String>): List<PressureSample> = rows(lines).mapNotNull { c ->
        if (c.size < 2) return@mapNotNull null
        val p = c[1].toDoubleOrNull() ?: return@mapNotNull null
        // Outside what air anywhere on land can be: a number cut short ("71" of "717.21"), not a mountain.
        if (p !in MIN_HPA..MAX_HPA) return@mapNotNull null
        PressureSample(c[0].toLongOrNull() ?: return@mapNotNull null, p)
    }.toList()

    private const val MIN_HPA = 300.0
    private const val MAX_HPA = 1100.0

    /**
     * Reads one recording file with [parse]; empty if there is none. A last line without its line end
     * was cut off mid-write, so its last number can't be trusted and it's left out.
     */
    fun <T> read(f: File, parse: (Sequence<String>) -> List<T>): List<T> {
        if (!f.exists() || f.length() == 0L) return emptyList()
        val whole = RandomAccessFile(f, "r").use { it.seek(it.length() - 1); it.read() == '\n'.code }
        return f.useLines { parse(if (whole) it else it.withoutLast()) }
    }

    private fun Sequence<String>.withoutLast(): Sequence<String> = sequence {
        var held: String? = null
        for (l in this@withoutLast) { held?.let { yield(it) }; held = l }
    }

    fun parseJumps(lines: Sequence<String>): List<Jump> = rows(lines).mapNotNull { c ->
        if (c.size < 3) return@mapNotNull null
        Jump(
            c[0].toLongOrNull() ?: return@mapNotNull null,
            c[1].toLongOrNull() ?: return@mapNotNull null,
            c[2].toDoubleOrNull() ?: return@mapNotNull null,
        )
    }.toList()

    const val MOTION_HEADER = "t_ms,yaw_dps,load_g,peak_g"

    fun motionLine(m: MotionSample): String = String.format(
        Locale.US, "%d,%s,%.2f,%.1f", m.tMs, if (m.yawDps.isNaN()) "" else "%.1f".format(Locale.US, m.yawDps), m.loadG, m.peakG,
    )

    fun parseMotion(lines: Sequence<String>): List<MotionSample> = rows(lines).mapNotNull { c ->
        if (c.size < 4) return@mapNotNull null
        MotionSample(
            c[0].toLongOrNull() ?: return@mapNotNull null,
            c[1].toDoubleOrNull() ?: Double.NaN,
            // Before 0.22 a broken sensor reading could leave "NaN" here for the rest of the day.
            c[2].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return@mapNotNull null,
            c[3].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return@mapNotNull null,
        )
    }.toList()

    /** Skips the header and blank/truncated lines (a crash can cut the last line short). */
    private fun rows(lines: Sequence<String>) = lines
        .filter { it.isNotBlank() && it[0].isDigit() }
        .map { it.split(',') }
}

/** Minimal GPX 1.1 export of the fused track (altitude is the fused one). */
object Gpx {
    fun write(summary: SessionSummary, name: String = "Ski day"): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<gpx version=\"1.1\" creator=\"Frostbyte\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        append("<trk><name>").append(name.replace("&", "&amp;").replace("<", "&lt;")).append("</name><trkseg>\n")
        for (p in summary.track) {
            append(String.format(Locale.US, "<trkpt lat=\"%.7f\" lon=\"%.7f\"><ele>%.1f</ele><time>%s</time></trkpt>\n",
                p.lat, p.lon, p.altM, java.time.Instant.ofEpochMilli(p.tMs)))
        }
        append("</trkseg></trk>\n</gpx>\n")
    }
}
