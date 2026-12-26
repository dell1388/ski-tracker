package dev.skitracker.core

import java.io.File
import kotlin.test.Test

/** Throwaway: a 7 h day at 1 and at 5 GPS fixes a second, for the emulator. */
class WriteDay {
    @Test fun write() {
        for (hz in listOf(1, 5)) {
            val dir = File("build/day$hz").apply { mkdirs() }
            val d = DemoData.generateDay(1_766_757_600_000L, 5)
            val end = d.startMs + 7 * 3_600_000L
            File(dir, "gps.csv").printWriter().use { w ->
                w.println(SessionCsv.GPS_HEADER)
                d.gps.filter { it.tMs <= end }.zipWithNext().forEach { (f, n) ->
                    for (k in 0 until hz) { val u = k.toDouble() / hz
                        w.println(SessionCsv.gpsLine(f.copy(tMs = f.tMs + ((n.tMs - f.tMs) * u).toLong(), lat = f.lat + (n.lat - f.lat) * u, lon = f.lon + (n.lon - f.lon) * u))) }
                }
            }
            File(dir, "baro.csv").printWriter().use { w -> w.println(SessionCsv.BARO_HEADER); d.baro.filter { it.tMs <= end }.forEach { w.println(SessionCsv.baroLine(it)) } }
            File(dir, "jumps.csv").printWriter().use { w -> w.println(SessionCsv.JUMPS_HEADER); d.jumps.filter { it.landMs <= end }.forEach { w.println(SessionCsv.jumpLine(it)) } }
            File(dir, "motion.csv").printWriter().use { w -> w.println(SessionCsv.MOTION_HEADER); d.motion.filter { it.tMs <= end }.forEach { w.println(SessionCsv.motionLine(it)) } }
            File(dir, "pistes.json").writeText(d.pistesJson)
            // The branch's own core may not know firstLiftMs yet.
            val l = SkiAnalyzer.analyze(d.gps.filter { it.tMs <= end }, d.baro.filter { it.tMs <= end }).lifts.minOf { it.startMs }
            File(dir, "first.txt").writeText("$l")
        }
    }
}
