package dev.skitracker.core

/** How two days are laid over each other. */
enum class TimeBase(val label: String) {
    /** The same time of day in both places; the same moment if they skied at the same time. */
    CLOCK("Time of day"),
    /** Both begin with the first lift or run. */
    START("From first lift"),
}

/** Laying two days over each other. [a] keeps its times; [b]'s are moved. */
object Compare {
    /** Days this far apart are on different mountains. */
    const val SAME_PLACE_M = 5_000.0

    /** When the skiing began: the first lift or run. */
    fun startOf(s: SessionSummary): Long = s.legs.filter { it.type != LegType.CLIMB }.minOfOrNull { it.startMs } ?: s.startMs

    /** True if both were out at the same moment. */
    fun together(a: SessionSummary, b: SessionSummary): Boolean = a.startMs < b.endMs && b.startMs < a.endMs

    /** By the clock when they skied at the same time; on different days from the start, since nobody begins at the same hour. */
    fun usual(a: SessionSummary, b: SessionSummary): TimeBase = if (together(a, b)) TimeBase.CLOCK else TimeBase.START

    /** What to add to [b]'s times to lay them over [a]'s. */
    fun shift(a: DayRecord, b: DayRecord, base: TimeBase): Long = when {
        base == TimeBase.START -> startOf(a.summary) - startOf(b.summary)
        together(a.summary, b.summary) -> 0
        else -> midnight(a) - midnight(b)
    }

    /** What the clock would have read 0:00 on the day, had no clock change come in between. */
    private fun midnight(d: DayRecord): Long {
        val t = java.time.Instant.ofEpochMilli(d.summary.startMs).atZone(d.zoneOrHere)
        return d.summary.startMs - t.toLocalTime().toNanoOfDay() / 1_000_000
    }

    /** True if the two belong on one map. */
    fun samePlace(a: List<TrackPoint>, b: List<TrackPoint>): Boolean {
        val p = Overpass.bbox(a, SAME_PLACE_M) ?: return false
        val q = Overpass.bbox(b, 0.0) ?: return false
        return p.south <= q.north && q.south <= p.north && p.west <= q.east && q.west <= p.east
    }

    /** Height skied so far, over the day: flat on lifts and breaks, ending at the day's total. x = ms. */
    fun verticalSoFar(s: SessionSummary): List<ChartPoint> {
        if (s.track.isEmpty()) return emptyList()
        val out = arrayListOf(ChartPoint(s.startMs.toDouble(), 0.0))
        var sum = 0.0
        for (l in s.runs) {
            out += ChartPoint(l.startMs.toDouble(), sum)
            // Down only: a dip in the run doesn't take any back, and the end is what the run counts for.
            var low = l.startAltM
            for (p in Insights.legTrack(s, l, 60)) if (p.altM < low) {
                low = p.altM
                out += ChartPoint(p.tMs.toDouble(), sum + (l.startAltM - low).coerceAtMost(l.verticalM))
            }
            sum += l.verticalM
            out += ChartPoint(l.endMs.toDouble(), sum)
        }
        out += ChartPoint(s.endMs.toDouble(), sum)
        return out
    }

    /**
     * Which two runs (by number) to put side by side first: each one's fastest down a trail they both
     * skied, the trail with the longest drop. Without one in common, each day's fastest run.
     */
    fun bestPair(a: List<RunItem>, b: List<RunItem>): Pair<Int, Int>? {
        if (a.isEmpty() || b.isEmpty()) return null
        fun best(runs: List<RunItem>) = runs.filter { it.trailKey != null }.groupBy { it.trailKey!! }.mapValues { (_, r) -> r.maxBy { it.leg.avgSpeedMps } }
        val x = best(a); val y = best(b)
        val trail = x.keys.filter { it in y }.maxByOrNull { minOf(x.getValue(it).leg.verticalM, y.getValue(it).leg.verticalM) }
        return if (trail != null) x.getValue(trail).no to y.getValue(trail).no
        else a.maxBy { it.leg.maxSpeedMps }.no to b.maxBy { it.leg.maxSpeedMps }.no
    }
}
