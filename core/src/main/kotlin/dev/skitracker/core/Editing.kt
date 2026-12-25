package dev.skitracker.core

/**
 * The state of the screen that edits a day's segments: one is picked, its ends can be moved and its
 * state changed. Everything done to a picked segment is one edit, however many small steps it took,
 * so one [undo] takes it back. Immutable: every step gives the next state.
 */
class Editing private constructor(
    /** The day as the analyzer sees it. */
    val raw: SessionSummary,
    /** Edits before the picked segment's own. */
    private val done: List<Edit>,
    /** The day with [done] applied, and the segment picked in it. */
    private val base: SessionSummary,
    private val from: Int,
    /** What the picked segment should be. */
    private val startMs: Long,
    private val endMs: Long,
    private val activity: Activity,
) {
    private val before: List<Span> = Edits.segments(base)
    private val mark: Edit.Mark? = if (before.isEmpty()) null else Edits.change(before, from, startMs, endMs, activity)

    val edits: List<Edit> = done + listOfNotNull(mark)
    /** The day with everything applied. */
    val day: SessionSummary = mark?.let { Edits.apply(base, listOf(it)) } ?: base
    val segments: List<Span> = Edits.segments(day)
    /** The picked segment in [segments]. */
    val picked: Int = if (mark == null) from else {
        val mid = (Edits.nearest(day.track, mark.startMs) + Edits.nearest(day.track, mark.endMs)) / 2
        segments.indexOfFirst { mid >= it.startMs && mid < it.endMs }.coerceAtLeast(0)
    }
    val span: Span get() = segments[picked]
    /** How far the picked segment can go: to where the recording starts or stops. */
    val reach: LongRange get() = Edits.reach(segments, picked)
    /** An end at the start or stop of the recording has nothing next to it to give time to, so it stays. */
    val startMoves: Boolean get() = span.startMs > reach.first
    val endMoves: Boolean get() = span.endMs < reach.last
    val canJoinPrevious: Boolean get() = startMoves
    val canJoinNext: Boolean get() = endMoves
    val canSplit: Boolean get() = span.endMs - span.startMs >= 2 * MIN_MS

    /** Picks segment [i] of [segments]. */
    fun pick(i: Int): Editing {
        if (segments.isEmpty()) return this
        val k = i.coerceIn(segments.indices)
        return if (k == picked && settled) this else at(edits, day, k)
    }

    fun pickAt(tMs: Long): Editing {
        val i = segments.indexOfFirst { tMs < it.endMs }
        return pick(if (i < 0) segments.size - 1 else i)
    }

    /** False while the picked segment has taken in a neighbour, so its ends aren't the ones set here. */
    private val settled: Boolean get() = mark == null || (span.startMs == startMs && span.endMs == endMs)

    fun become(a: Activity): Editing = if (a == span.activity) this else with(startMs, endMs, a)

    /** Where the picked segment's start would end up if moved to [tMs]. */
    fun startAt(tMs: Long): Long =
        Edits.nearest(day.track, tMs.coerceIn(reach.first, maxOf(span.startMs, span.endMs - MIN_MS)))
    fun endAt(tMs: Long): Long =
        Edits.nearest(day.track, tMs.coerceIn(minOf(span.endMs, span.startMs + MIN_MS), reach.last))

    fun moveStart(tMs: Long): Editing {
        if (!startMoves) return this
        if (!settled) return pick(picked).moveStart(tMs)
        val t = startAt(tMs)
        return if (t >= endMs) this else with(t, endMs, activity)
    }

    fun moveEnd(tMs: Long): Editing {
        if (!endMoves) return this
        if (!settled) return pick(picked).moveEnd(tMs)
        val t = endAt(tMs)
        return if (t <= startMs) this else with(startMs, t, activity)
    }

    /** The segments as they'd be with the picked one from [a] to [b]: for following a finger. */
    fun preview(a: Long, b: Long): List<Span> {
        val m = Edits.change(segments, picked, a, b, span.activity) ?: return segments
        return Edits.paint(segments, m, day.track, day.pauses)
    }

    /** Cuts the picked segment in the middle and picks the second half, whose start is the cut. */
    fun split(): Editing {
        if (!canSplit) return this
        val m = Edits.split(segments, picked, (span.startMs + span.endMs) / 2)
        val d = Edits.apply(day, listOf(m))
        return at(edits + m, d, (picked + 1).coerceAtMost(Edits.segments(d).size - 1))
    }

    /** Takes the segment before or after into the picked one. */
    fun join(next: Boolean): Editing {
        if (if (next) !canJoinNext else !canJoinPrevious) return this
        val o = segments[if (next) picked + 1 else picked - 1]
        val m = Edit.Mark(minOf(o.startMs, span.startMs), maxOf(o.endMs, span.endMs), span.activity)
        return at(edits + m, Edits.apply(day, listOf(m)), if (next) picked else picked - 1)
    }

    fun trim(startMs: Long, endMs: Long, madeMs: Long): Editing {
        val e = edits + Edit.Trim(startMs, endMs, madeMs)
        val d = Edits.apply(raw, e)
        return if (d.track.size < 2) this else at(e, d, near(d, span.startMs))
    }

    /** Takes back everything done to the picked segment, or else the last edit before it. */
    fun undo(): Editing {
        if (mark != null) return at(done, base, from)
        val last = done.lastOrNull() ?: return this
        val e = done.dropLast(1)
        val d = Edits.apply(raw, e)
        val t = when (last) {
            is Edit.Mark -> (last.startMs + last.endMs) / 2
            is Edit.Split -> last.tMs
            is Edit.Merge -> last.tMs
            is Edit.Retype -> last.tMs
            is Edit.Trim -> span.startMs
        }
        return at(e, d, near(d, t))
    }

    fun reset(): Editing = if (edits.isEmpty()) this else at(emptyList(), raw, near(raw, span.startMs))

    private fun with(a: Long, b: Long, x: Activity) = Editing(raw, done, base, from, a, b, x)

    private fun at(edits: List<Edit>, day: SessionSummary, i: Int) = start(raw, edits, day, i)

    companion object {
        /** No segment is made shorter than this. */
        const val MIN_MS = 5_000L

        private fun near(d: SessionSummary, t: Long) =
            Edits.segments(d).let { s -> s.indexOfFirst { t < it.endMs }.let { if (it < 0) s.size - 1 else it } }.coerceAtLeast(0)

        private fun start(raw: SessionSummary, edits: List<Edit>, day: SessionSummary, i: Int): Editing {
            val o = Edits.segments(day).getOrNull(i) ?: Span(Activity.STANDING, 0, 0)
            return Editing(raw, edits, day, i, o.startMs, o.endMs, o.activity)
        }

        fun of(raw: SessionSummary, edits: List<Edit>): Editing = start(raw, edits, Edits.apply(raw, edits), 0)
    }
}
