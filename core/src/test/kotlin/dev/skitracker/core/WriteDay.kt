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
            // The lift and the trail taken most, as the app should show them: name;times;seconds
            val stored = SkiAnalyzer.analyze(SessionCsv.read(File(dir, "gps.csv"), SessionCsv::parseGps), SessionCsv.read(File(dir, "baro.csv"), SessionCsv::parseBaro))
            val places = Averages.sort(Averages.ofDay(DayRecord("1", stored, TrailMatcher.match(stored, Overpass.parse(d.pistesJson)))), PlaceSort.COUNT)
            File(dir, "avg.txt").writeText(listOf(PisteKind.RUN, PisteKind.LIFT).joinToString("\n", postfix = "\n") { k -> places.first { it.kind == k }.let { "${it.name};${it.count};${it.avgTimeS}" } })
            // The same day with one hard blow right before one of its own stops on a run.
            val gps = d.gps.filter { it.tMs <= end }; val baro = d.baro.filter { it.tMs <= end }; val m = d.motion.filter { it.tMs <= end }
            val clean = SkiAnalyzer.analyze(gps, baro, motion = m); check(clean.wipeouts.isEmpty())
            val stops = clean.track.indices.filter { i -> i > 6 && clean.track[i].speedMps < 1 && clean.track[i - 3].speedMps > 4 && clean.runs.any { clean.track[i].tMs in it.startMs + 60_000..it.endMs - 30_000 } }
            val (t, f) = stops.asSequence().map { clean.track[it - 3].tMs }.map { t -> t to m.indexOfFirst { it.tMs >= t }.let { k -> m.mapIndexed { i, x -> if (i == k) x.copy(peakG = x.loadG + 6) else x } } }
                .first { (_, f) -> SkiAnalyzer.analyze(gps, baro, motion = f).wipeouts.size == 1 }
            File(dir, "fall.csv").printWriter().use { w -> w.println(SessionCsv.MOTION_HEADER); f.forEach { w.println(SessionCsv.motionLine(it)) } }
            File(dir, "fall.txt").writeText("${SkiAnalyzer.analyze(gps, baro, motion = SessionCsv.parseMotion(f.map(SessionCsv::motionLine).asSequence())).wipeouts.single().tMs} $t")
        }
    }
}
