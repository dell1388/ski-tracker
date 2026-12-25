package dev.skitracker.core

/** What you were doing: every moment of a day falls in one of these. */
enum class Activity(val label: String) {
    SKIING("Skiing"),
    LIFT("Lift"),
    LIFT_LINE("Lift line"),
    CLIMB("Hiking up"),
    WALKING("Walking"),
    STANDING("Standing"),
    BREAK("Break"),
}

data class Span(val activity: Activity, val startMs: Long, val endMs: Long) {
    val durationS: Double get() = (endMs - startMs) / 1000.0
}

/**
 * The whole day as back-to-back spans: runs, lifts and climbs from the analyzer, the queue
 * before each lift, and the rest split by movement into walking, standing and breaks
 * (standing still for [BREAK_S] or more). Time between two recordings of a day is left out.
 * Once segments were set by hand, the day's own list ([SessionSummary.spans]) is the answer.
 */
object Timeline {
    const val WALK_MPS = 0.6
    const val MIN_SPAN_S = 20.0
    const val BREAK_S = 10 * 60.0

    fun of(s: SessionSummary): List<Span> {
        s.spans?.let { return it }
        val tr = s.track
        if (tr.size < 2) return emptyList()
        val fixed = ArrayList<Span>()
        for (leg in s.legs) {
            if (leg.type == LegType.LIFT && leg.waitS > 0) {
                fixed += Span(Activity.LIFT_LINE, leg.startMs - (leg.waitS * 1000).toLong(), leg.startMs)
            }
            fixed += Span(
                when (leg.type) { LegType.RUN -> Activity.SKIING; LegType.LIFT -> Activity.LIFT; LegType.CLIMB -> Activity.CLIMB },
                leg.startMs, leg.endMs,
            )
        }
        fixed.sortBy { it.startMs }
        val out = ArrayList<Span>()
        var cursor = tr.first().tMs
        for (f in fixed) {
            if (f.startMs > cursor) out += recorded(s, cursor, f.startMs)
            val a = maxOf(f.startMs, cursor)
            if (f.endMs > a) { out += f.copy(startMs = a); cursor = f.endMs }
        }
        if (tr.last().tMs > cursor) out += recorded(s, cursor, tr.last().tMs)
        return out
    }

    /** [gap] for the parts of [a]..[b] that were recorded. */
    private fun recorded(s: SessionSummary, a: Long, b: Long): List<Span> {
        val out = ArrayList<Span>()
        var from = a
        for (p in s.pauses) {
            if (p.last <= from || p.first >= b) continue
            if (p.first > from) out += gap(s.track, from, p.first)
            from = minOf(p.last, b)
        }
        if (b > from) out += gap(s.track, from, b)
        return out
    }

    /** Time between the analyzer's legs, split into walking, standing and breaks. */
    private fun gap(tr: List<TrackPoint>, a: Long, b: Long): List<Span> {
        var i = lowerBound(tr, a)
        val raw = ArrayList<Span>()
        var t = a
        var moving: Boolean? = null
        var start = a
        while (i < tr.size && tr[i].tMs < b) {
            val m = tr[i].speedMps >= WALK_MPS
            if (moving == null) moving = m
            else if (m != moving) {
                raw += Span(if (moving) Activity.WALKING else Activity.STANDING, start, tr[i].tMs)
                start = tr[i].tMs; moving = m
            }
            t = tr[i].tMs
            i++
        }
        raw += Span(if (moving == true) Activity.WALKING else Activity.STANDING, start, b)
        // Short flickers join the span before them.
        val merged = ArrayList<Span>()
        for (sp in raw) {
            val last = merged.lastOrNull()
            when {
                last == null -> merged += sp
                sp.durationS < MIN_SPAN_S || last.activity == sp.activity -> merged[merged.size - 1] = last.copy(endMs = sp.endMs)
                last.durationS < MIN_SPAN_S -> merged[merged.size - 1] = sp.copy(startMs = last.startMs)
                else -> merged += sp
            }
        }
        // Joining can leave neighbours of the same kind.
        val joined = ArrayList<Span>()
        for (sp in merged) {
            val last = joined.lastOrNull()
            if (last != null && last.activity == sp.activity) joined[joined.size - 1] = last.copy(endMs = sp.endMs) else joined += sp
        }
        return joined.map { if (it.activity == Activity.STANDING && it.durationS >= BREAK_S) it.copy(activity = Activity.BREAK) else it }
    }

    private fun lowerBound(tr: List<TrackPoint>, t: Long): Int {
        var lo = 0; var hi = tr.size
        while (lo < hi) { val m = (lo + hi) / 2; if (tr[m].tMs < t) lo = m + 1 else hi = m }
        return lo
    }

    /** Seconds per activity, every activity present (0 if none). */
    fun totals(spans: List<Span>): Map<Activity, Double> =
        Activity.entries.associateWith { a -> spans.filter { it.activity == a }.sumOf { it.durationS } }

    fun at(spans: List<Span>, tMs: Long): Activity? = spans.firstOrNull { tMs >= it.startMs && tMs < it.endMs }?.activity
}
