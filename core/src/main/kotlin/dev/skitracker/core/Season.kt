package dev.skitracker.core

import java.time.Instant
import java.time.ZoneId

/** One recorded day plus its trail matches (null when pistes weren't fetched for it). */
data class DayRecord(
    val id: String,
    val summary: SessionSummary,
    val trails: List<LegTrails?>? = null,
    /** Ski area name, from the cached map data. */
    val area: String? = null,
    /** The time zone it was recorded in; null for days from before 0.22, which follow the phone's. */
    val zone: ZoneId? = null,
    /** Set when [summary] came without its track, to save memory (see [DayDigest]). */
    val digest: DayDigest? = null,
) {
    val zoneOrHere: ZoneId get() = zone ?: ZoneId.systemDefault()

    /** The summary with at least the points of its runs. May read from storage: not for the main thread. */
    fun withTrack(): SessionSummary = digest?.let { summary.copy(track = it.track()) } ?: summary
}

/** A single run, located in the season. */
data class RunRef(
    val dayId: String,
    val dayStartMs: Long,
    /** 1-based run number within its day. */
    val runNo: Int,
    val leg: Leg,
    val trail: String?,
    val trailDetail: String?,
    val zone: ZoneId? = null,
)

/** All runs on one named trail across the season, oldest first. */
data class TrailHistory(val name: String, val detail: String?, val runs: List<RunRef>) {
    val count: Int get() = runs.size
    val fastestTopSpeed: RunRef get() = runs.maxBy { it.leg.maxSpeedMps }
    val quickestDescent: RunRef get() = runs.minBy { it.leg.durationS }
    val bestAvgSpeed: RunRef get() = runs.maxBy { it.leg.avgSpeedMps }
}

data class SeasonSummary(
    val label: String,
    val days: List<DayRecord>,
    val runs: List<RunRef>,
    val trails: List<TrailHistory>,
) {
    val dayCount: Int get() = days.size
    val runCount: Int get() = runs.size
    val totalVerticalM: Double get() = runs.sumOf { it.leg.verticalM }
    val distanceM: Double get() = runs.sumOf { it.leg.distanceM }
    val runTimeS: Double get() = runs.sumOf { it.leg.durationS }
    val liftTimeS: Double get() = days.sumOf { it.summary.liftTimeS }
    val liftWaitS: Double get() = days.sumOf { it.summary.liftWaitS }
    val liftCount: Int get() = days.sumOf { it.summary.liftCount }
    val activeS: Double get() = days.sumOf { it.summary.activeS }
    val skiingFraction: Double get() = if (activeS > 0) runTimeS / activeS else 0.0
    val jumpCount: Int get() = runs.sumOf { it.leg.jumps.size }

    val fastestRun: RunRef? get() = runs.maxByOrNull { it.leg.maxSpeedMps }
    val biggestRun: RunRef? get() = runs.maxByOrNull { it.leg.verticalM }
    val longestRun: RunRef? get() = runs.maxByOrNull { it.leg.distanceM }
    val biggestAir: Pair<RunRef, Jump>? get() =
        runs.flatMap { r -> r.leg.jumps.map { r to it } }.maxByOrNull { it.second.airtimeS }
    val bestDay: DayRecord? get() = days.maxByOrNull { it.summary.totalVerticalM }

    fun topBySpeed(n: Int = 5) = runs.sortedByDescending { it.leg.maxSpeedMps }.take(n)
    fun topByVertical(n: Int = 5) = runs.sortedByDescending { it.leg.verticalM }.take(n)
}

object Season {
    /** Northern-hemisphere ski season: July through June, e.g. "2026/27". */
    fun label(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val d = Instant.ofEpochMilli(ms).atZone(zone)
        val start = if (d.monthValue >= 7) d.year else d.year - 1
        return String.format(java.util.Locale.US, "%d/%02d", start, (start + 1) % 100)
    }

    /** Seasons newest first. */
    fun bySeason(days: List<DayRecord>, zone: ZoneId = ZoneId.systemDefault()): List<SeasonSummary> =
        days.groupBy { label(it.summary.startMs, it.zone ?: zone) }
            .toSortedMap(compareByDescending { it })
            .map { (label, d) -> summarize(label, d) }

    fun summarize(label: String, days: List<DayRecord>): SeasonSummary {
        val sorted = days.sortedBy { it.summary.startMs }
        val runs = ArrayList<RunRef>()
        for (day in sorted) {
            var n = 0
            for ((i, leg) in day.summary.legs.withIndex()) {
                if (leg.type != LegType.RUN) continue
                n++
                val primary = day.trails?.getOrNull(i)?.primary
                runs += RunRef(day.id, day.summary.startMs, n, leg, primary?.name, primary?.detail, day.zone)
            }
        }
        val trails = runs
            .filter { it.trail != null && !it.trail.startsWith("Unnamed") }
            .groupBy { it.trail!!.trim().lowercase() }
            .map { (_, rs) -> TrailHistory(rs.first().trail!!, rs.first().trailDetail, rs) }
            .sortedWith(compareByDescending<TrailHistory> { it.count }.thenBy { it.name })
        return SeasonSummary(label, sorted, runs, trails)
    }
}
