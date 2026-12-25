package dev.skitracker.core
import java.io.File
import kotlin.test.Test
class WriteDay {
    @Test fun write() {
        val d = DemoData.season(1, 0L + 9 * 3_600_000L, seed = 3).first()
        val dir = File("build/day").apply { mkdirs() }
        println("DAY ${d.startMs} ${d.gps.first().tMs} ${d.gps.last().tMs}")
        File(dir, "gps.csv").writeText(SessionCsv.GPS_HEADER + "\n" + d.gps.joinToString("\n") { SessionCsv.gpsLine(it) } + "\n")
        File(dir, "baro.csv").writeText(SessionCsv.BARO_HEADER + "\n" + d.baro.joinToString("\n") { SessionCsv.baroLine(it) } + "\n")
        File(dir, "jumps.csv").writeText(SessionCsv.JUMPS_HEADER + "\n" + d.jumps.joinToString("\n") { SessionCsv.jumpLine(it) } + "\n")
        File(dir, "motion.csv").writeText(SessionCsv.MOTION_HEADER + "\n" + d.motion.joinToString("\n") { SessionCsv.motionLine(it) } + "\n")
        val s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps, d.motion)
        File(dir, "expect.txt").writeText("runs ${s.runCount} lifts ${s.liftCount}\n")
        val r = s.runs[2]
        File(dir, "mark.txt").writeText("${r.startMs} ${r.endMs}\n")
    }
}
