package dev.skitracker.core

import java.time.Instant
import java.time.ZoneId

/** A milestone. [earnedMs] is the day it was first reached, null if not yet. */
data class Badge(val id: String, val title: String, val detail: String, val earnedMs: Long?, val progress: Double, val zone: ZoneId? = null)

/**
 * Milestones from every recorded day. Imperial thresholds (10,000 ft days, 50 mph) because
 * that's how North American skiers count; the detail text says what it takes.
 */
object Badges {
    private const val FT = 0.3048
    private const val MPH = 0.44704

    fun evaluate(days: List<DayRecord>, zone: ZoneId = ZoneId.systemDefault(), conditions: Map<String, Conditions> = emptyMap()): List<Badge> {
        val sorted = days.sortedBy { it.summary.startMs }
        val out = ArrayList<Badge>()

        fun firstDay(id: String, title: String, detail: String, progress: (List<DayRecord>) -> Double, test: (DayRecord) -> Boolean) {
            val hit = sorted.firstOrNull(test)
            out += Badge(id, title, detail, hit?.summary?.startMs, if (hit != null) 1.0 else progress(sorted).coerceIn(0.0, 0.99), hit?.zone)
        }
        fun cumulative(id: String, title: String, detail: String, goal: Double, value: (DayRecord) -> Double) {
            var sum = 0.0
            var at: DayRecord? = null
            for (d in sorted) { sum += value(d); if (at == null && sum >= goal) at = d }
            out += Badge(id, title, detail, at?.summary?.startMs, (sum / goal).coerceAtMost(1.0), at?.zone)
        }
        val maxOfDays = { f: (DayRecord) -> Double -> { l: List<DayRecord> -> l.maxOfOrNull(f) ?: 0.0 } }

        cumulative("days1", "First tracks", "Record a ski day", 1.0) { 1.0 }
        cumulative("days10", "Regular", "10 ski days", 10.0) { 1.0 }
        cumulative("days25", "Ski bum", "25 ski days", 25.0) { 1.0 }
        for ((ft, name) in listOf(10_000 to "10K day", 20_000 to "20K day", 30_000 to "30K day")) {
            val m = ft * FT
            firstDay("vert$ft", name, "%,d ft of vertical in one day".format(ft), { l -> (maxOfDays { it.summary.totalVerticalM })(l) / m }) { it.summary.totalVerticalM >= m }
        }
        cumulative("season100k", "Hundred grand", "100,000 ft of vertical in total", 100_000 * FT) { it.summary.totalVerticalM }
        cumulative("million", "Millionaire", "1,000,000 ft of vertical in total", 1_000_000 * FT) { it.summary.totalVerticalM }
        firstDay("runs20", "Lap dog", "20 runs in one day", { l -> (l.maxOfOrNull { it.summary.runCount } ?: 0) / 20.0 }) { it.summary.runCount >= 20 }
        for (mph in listOf(30, 40, 50)) {
            firstDay("speed$mph", "$mph mph", "Top speed of $mph mph", { l -> (maxOfDays { it.summary.topSpeedMps })(l) / (mph * MPH) }) { it.summary.topSpeedMps >= mph * MPH }
        }
        firstDay("air", "Airborne", "Land a jump", { 0.0 }) { it.summary.jumpCount > 0 }
        firstDay("air1", "Hang time", "A full second in the air", { l -> (maxOfDays { it.summary.longestAirS })(l) }) { it.summary.longestAirS >= 1.0 }
        fun grade(d: DayRecord) = RunQuery.fromDay(d).map { it.grade }
        firstDay("black", "Into the black", "Ski a black run", { 0.0 }) { Grade.BLACK in grade(it) || Grade.DOUBLE in grade(it) }
        firstDay("double", "Double trouble", "Ski a double black run", { 0.0 }) { Grade.DOUBLE in grade(it) }
        val areas = sorted.mapNotNull { it.area }.distinct()
        val third = sorted.mapNotNull { it.area }.distinct().getOrNull(2)
        out += Badge("areas3", "Explorer", "Ski 3 different mountains", third?.let { a -> sorted.first { it.area == a }.summary.startMs },
            (areas.size / 3.0).coerceAtMost(1.0), third?.let { a -> sorted.first { it.area == a }.zone })
        fun hour(d: DayRecord, ms: Long) = Instant.ofEpochMilli(ms).atZone(d.zone ?: zone).let { it.hour + it.minute / 60.0 }
        firstDay("early", "Early bird", "First run before 9:00", { 0.0 }) { d -> d.summary.runs.firstOrNull()?.let { hour(d, it.startMs) < 9.0 } == true }
        firstDay("last", "Last chair", "A run after 3:45 pm", { 0.0 }) { d -> d.summary.runs.lastOrNull()?.let { hour(d, it.endMs) >= 15.75 } == true }
        firstDay("powder", "Powder day", "Ski a day with 6 in (15 cm) of new snow", { 0.0 }) { d ->
            (conditions[d.id]?.newSnowCm ?: 0.0) >= 15.0
        }
        // Earned first, newest first; then the closest to earning.
        return out.sortedWith(compareBy<Badge> { it.earnedMs == null }.thenByDescending { it.earnedMs ?: 0L }.thenByDescending { it.progress })
    }
}
