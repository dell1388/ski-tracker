package dev.skitracker.core

/** Trail rating, grouped the way North American trail maps show it. */
enum class Grade(val label: String) {
    GREEN("Green"), BLUE("Blue"), BLACK("Black"), DOUBLE("Double black"), FREERIDE("Off-piste"), UNRATED("Unrated");

    companion object {
        /** From OSM piste:difficulty. */
        fun of(detail: String?): Grade = when (detail?.lowercase()) {
            "novice", "easy" -> GREEN
            "intermediate" -> BLUE
            "advanced" -> BLACK
            "expert", "extreme" -> DOUBLE
            "freeride" -> FREERIDE
            else -> UNRATED
        }
    }
}

/** What a list of runs can be ordered by. [highFirst]: the natural order puts big values first. */
enum class RunSort(val label: String, val highFirst: Boolean) {
    TIME("Time of day", false),
    TOP("Top speed", true),
    AVG("Avg speed", true),
    VERTICAL("Vertical", true),
    DISTANCE("Distance", true),
    DURATION("Duration", false),
    STEEPEST("Steepest", true),
    AIR("Air", true),
    TURNS("Turns", true),
    FORCE("Turn force", true),
}

/** Personal bests a run holds on its trail. */
enum class TrailBest(val label: String) { FASTEST("Fastest"), QUICKEST("Quickest") }

/** One run, with what sorting and filtering need. */
data class RunItem(
    val dayId: String,
    val dayStartMs: Long,
    /** 1-based run number in its day. */
    val no: Int,
    val leg: Leg,
    /** Main trail's name (for grouping), and the full label ("A → B") for display. */
    val trail: String?,
    val trailLabel: String?,
    val grade: Grade,
    val steepestDeg: Double,
    /** Ski area name, when known. */
    val area: String?,
    /** Turn count and average turn force; 0 for days without motion data. */
    val turns: Int = 0,
    val turnG: Double = 0.0,
    /** The day's time zone; null if not known. */
    val zone: java.time.ZoneId? = null,
) {
    val bestAirS: Double get() = leg.jumps.maxOfOrNull { it.airtimeS } ?: 0.0
    val trailKey: String? get() = trail?.takeUnless { it.startsWith("Unnamed") }?.trim()?.lowercase()
}

/** Empty sets and blank text mean "no limit". */
data class RunFilter(
    val grades: Set<Grade> = emptySet(),
    val text: String = "",
    val jumpsOnly: Boolean = false,
    val areas: Set<String> = emptySet(),
    val sinceMs: Long? = null,
    val bestsOnly: Boolean = false,
) {
    val isEmpty: Boolean get() = this == RunFilter()
}

object RunQuery {

    /** The day's runs, in order. [area] is the ski area for every run of the day. */
    fun fromDay(rec: DayRecord, area: String? = null): List<RunItem> {
        // A day without its track brings these along ready-made.
        val ready = rec.digest?.runs
        val steepest = if (ready == null) Insights.runs(rec.summary).associate { it.leg to it.steepestPitchDeg } else emptyMap()
        var n = 0
        return rec.summary.legs.mapIndexedNotNull { i, leg ->
            if (leg.type != LegType.RUN) return@mapIndexedNotNull null
            n++
            val t = rec.trails?.getOrNull(i)
            val x = ready?.getOrNull(n - 1) ?: TurnStats.of(rec.summary, leg).let { RunExtras(steepest[leg] ?: 0.0, it.count, it.avgTurnG) }
            RunItem(
                rec.id, rec.summary.startMs, n, leg, t?.primary?.name, t?.label, Grade.of(t?.primary?.detail),
                x.steepestDeg, area, x.turns, x.turnG, rec.zone,
            )
        }
    }

    private fun value(r: RunItem, sort: RunSort): Double = when (sort) {
        RunSort.TIME -> r.leg.startMs.toDouble()
        RunSort.TOP -> r.leg.maxSpeedMps
        RunSort.AVG -> r.leg.avgSpeedMps
        RunSort.VERTICAL -> r.leg.verticalM
        RunSort.DISTANCE -> r.leg.distanceM
        RunSort.DURATION -> r.leg.durationS
        RunSort.STEEPEST -> r.steepestDeg
        RunSort.AIR -> r.bestAirS
        RunSort.TURNS -> r.turns.toDouble()
        RunSort.FORCE -> r.turnG
    }

    /**
     * Filtered and sorted. [reversed] flips the sort's natural order. Ties keep time order.
     * [bests] is needed only for [RunFilter.bestsOnly].
     */
    fun apply(
        runs: List<RunItem>,
        filter: RunFilter,
        sort: RunSort,
        reversed: Boolean = false,
        bests: Map<RunItem, Set<TrailBest>> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
    ): List<RunItem> {
        val text = filter.text.trim().lowercase()
        val kept = runs.filter { r ->
            (filter.grades.isEmpty() || r.grade in filter.grades) &&
                (text.isEmpty() || (r.trailLabel ?: "").lowercase().contains(text) || "run ${r.no}" == text) &&
                (!filter.jumpsOnly || r.leg.jumps.isNotEmpty()) &&
                (filter.areas.isEmpty() || r.area in filter.areas) &&
                (filter.sinceMs == null || r.leg.startMs >= nowMs - filter.sinceMs) &&
                (!filter.bestsOnly || bests[r].orEmpty().isNotEmpty())
        }
        val chrono = kept.sortedBy { it.leg.startMs }
        val highFirst = sort.highFirst != reversed
        return if (highFirst) chrono.sortedByDescending { value(it, sort) } else chrono.sortedBy { value(it, sort) }
    }

    /** For each named trail skied more than once: its fastest (top speed) and quickest (time) run. */
    fun trailBests(runs: List<RunItem>): Map<RunItem, Set<TrailBest>> {
        val out = HashMap<RunItem, MutableSet<TrailBest>>()
        for ((_, rs) in runs.filter { it.trailKey != null }.groupBy { it.trailKey }) {
            if (rs.size < 2) continue
            out.getOrPut(rs.maxBy { it.leg.maxSpeedMps }) { mutableSetOf() } += TrailBest.FASTEST
            out.getOrPut(rs.minBy { it.leg.durationS }) { mutableSetOf() } += TrailBest.QUICKEST
        }
        return out
    }
}
