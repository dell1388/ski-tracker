package dev.skitracker.core

/**
 * Hand fixes to what a day was split into. Each edit names moments, not positions in a list, so
 * edits still apply when the analyzer changes. Applied in order on top of the analyzer's result;
 * the raw recording is never changed.
 */
sealed class Edit {
    /**
     * Keep only [startMs]..[endMs] (drop the drive home, the walk from the car…). Says nothing about
     * what was recorded after [madeMs], when the trim was made, so a day can go on after it (0 = not known).
     */
    data class Trim(val startMs: Long, val endMs: Long, val madeMs: Long = 0) : Edit()
    /**
     * [startMs]..[endMs] was one segment of [activity], whatever was there before. [fromMs]..[toMs]
     * is where that segment used to reach: time it gave up goes to the segment next to it.
     */
    data class Mark(
        val startMs: Long, val endMs: Long, val activity: Activity,
        val fromMs: Long = startMs, val toMs: Long = endMs,
    ) : Edit()
    // Made by versions before 0.21; still read.
    /** Split the leg that contains [tMs] into two at that moment. */
    data class Split(val tMs: Long) : Edit()
    /** Join the leg that contains [tMs] with the next one. */
    data class Merge(val tMs: Long) : Edit()
    /** Make the leg that contains [tMs] a [type] (run ↔ lift). */
    data class Retype(val tMs: Long, val type: LegType) : Edit()
}

object Edits {
    /** Segments shorter than this between two others are only rounding, and not worth a row to edit. */
    private const val SLIVER_MS = 3_000L

    fun format(edits: List<Edit>): String = edits.joinToString("\n") {
        when (it) {
            is Edit.Trim -> "trim ${it.startMs} ${it.endMs}" + if (it.madeMs > 0) " ${it.madeMs}" else ""
            is Edit.Mark -> "mark ${it.startMs} ${it.endMs} ${it.activity.name} ${it.fromMs} ${it.toMs}"
            is Edit.Split -> "split ${it.tMs}"
            is Edit.Merge -> "merge ${it.tMs}"
            is Edit.Retype -> "type ${it.tMs} ${it.type.name}"
        }
    }

    fun parse(text: String): List<Edit> = text.lines().mapNotNull { line ->
        val p = line.trim().split(Regex("\\s+"))
        runCatching {
            when (p[0]) {
                "trim" -> Edit.Trim(p[1].toLong(), p[2].toLong(), p.getOrNull(3)?.toLong() ?: 0)
                "mark" -> Edit.Mark(p[1].toLong(), p[2].toLong(), Activity.valueOf(p[3]), p[4].toLong(), p[5].toLong())
                "split" -> Edit.Split(p[1].toLong())
                "merge" -> Edit.Merge(p[1].toLong())
                "type" -> Edit.Retype(p[1].toLong(), LegType.valueOf(p[2]))
                else -> null
            }
        }.getOrNull()
    }

    /** The midpoint of a leg: a moment that names it in an edit. */
    fun at(leg: Leg): Long = (leg.startMs + leg.endMs) / 2

    // ---- making edits --------------------------------------------------------------------

    /** The day's segments as they can be edited: back to back, without the slivers rounding leaves. */
    fun segments(s: SessionSummary): List<Span> {
        s.spans?.let { return it }
        val out = ArrayList<Span>()
        for (sp in Timeline.of(s)) {
            val last = out.lastOrNull()?.takeIf { it.endMs == sp.startMs }
            when {
                last != null && small(sp) -> out[out.size - 1] = last.copy(endMs = sp.endMs)
                last != null && small(last) -> out[out.size - 1] = sp.copy(startMs = last.startMs)
                else -> out += sp
            }
        }
        return out
    }

    private fun small(sp: Span) = sp.endMs - sp.startMs < SLIVER_MS && type(sp.activity) == null

    /** How far segment [i]'s ends can go: as far as the recording runs on without a stop. */
    fun reach(spans: List<Span>, i: Int): LongRange {
        var a = i
        while (a > 0 && spans[a - 1].endMs == spans[a].startMs) a--
        var b = i
        while (b + 1 < spans.size && spans[b + 1].startMs == spans[b].endMs) b++
        return spans[a].startMs..spans[b].endMs
    }

    /**
     * The edit that makes segment [i] go from [startMs] to [endMs] as [activity]; null if that's what
     * it is. The segments next to it give or take the time. Changed into what the segment next to it
     * already is, the two become one, unless that end was moved by hand.
     */
    fun change(spans: List<Span>, i: Int, startMs: Long, endMs: Long, activity: Activity): Edit.Mark? {
        val o = spans[i]
        if (startMs == o.startMs && endMs == o.endMs && activity == o.activity) return null
        var a = startMs
        var b = endMs
        if (activity != o.activity) {
            if (a == o.startMs) spans.getOrNull(i - 1)?.takeIf { it.endMs == a && it.activity == activity }?.let { a = it.startMs }
            if (b == o.endMs) spans.getOrNull(i + 1)?.takeIf { it.startMs == b && it.activity == activity }?.let { b = it.endMs }
        }
        return Edit.Mark(a, b, activity, minOf(a, o.startMs), maxOf(b, o.endMs))
    }

    /** Cuts segment [i] in two at [tMs]; both halves stay what it was. */
    fun split(spans: List<Span>, i: Int, tMs: Long): Edit.Mark = Edit.Mark(spans[i].startMs, tMs, spans[i].activity)

    // ---- applying them -------------------------------------------------------------------

    fun apply(s: SessionSummary, edits: List<Edit>): SessionSummary {
        if (edits.isEmpty()) return s
        var track = s.track
        var legs = s.legs
        var pauses = s.pauses
        var spans = s.spans
        /** Legs whose segment is as it was, so nothing about them has to be worked out again. */
        val known = HashMap<Span, Leg>()
        val jumps = s.airs.ifEmpty { s.legs.flatMap { it.jumps } }
        fun rebuild(type: LegType, a: Long, b: Long, waitS: Double = 0.0) =
            SkiAnalyzer.legFrom(track, type, a, b, jumps, waitS)
        fun find(t: Long) = legs.indexOfFirst { t in it.startMs..it.endMs }
        fun learn(list: List<Span>) {
            var i = 0
            for (l in legs) {
                val mid = at(l)
                while (i < list.size && list[i].endMs < mid) i++
                val sp = list.getOrNull(i) ?: break
                if (type(sp.activity) == l.type && mid >= sp.startMs) known[sp] = l
            }
        }
        spans?.let { learn(it) }

        for (e in edits) {
            if (e is Edit.Mark) {
                if (track.size < 2) continue
                val now = spans ?: segments(s.copy(legs = legs, track = track, pauses = pauses)).also { learn(it) }
                spans = paint(now, e, track, pauses)
                continue
            }
            val set = spans
            if (set != null && e !is Edit.Trim) {
                // An edit from before 0.21 on top of newer ones: the same thing, said about segments.
                val t = when (e) { is Edit.Split -> e.tMs; is Edit.Merge -> e.tMs; is Edit.Retype -> e.tMs; else -> continue }
                val i = set.indexOfFirst { t >= it.startMs && t < it.endMs && type(it.activity) != null }
                if (i < 0) continue
                val m = when (e) {
                    is Edit.Split -> if (t > set[i].startMs) split(set, i, t) else null
                    is Edit.Merge -> set.drop(i + 1).firstOrNull { type(it.activity) != null }?.let { Edit.Mark(set[i].startMs, it.endMs, set[i].activity) }
                    is Edit.Retype -> Edit.Mark(set[i].startMs, set[i].endMs, activity(e.type))
                    else -> null
                }
                if (m != null) spans = paint(set, m, track, pauses)
                continue
            }
            legs = when (e) {
                is Edit.Trim -> {
                    val later = if (e.madeMs > 0) e.madeMs else Long.MAX_VALUE
                    track = track.filter { it.tMs in e.startMs..e.endMs || it.tMs > later }
                    // What was cut off next to a stop is part of the stop.
                    pauses = pauses.mapNotNull { p ->
                        val a = track.lastOrNull { it.tMs <= p.first }?.tMs
                        val b = track.firstOrNull { it.tMs >= p.last }?.tMs
                        if (a != null && b != null) a..b else null
                    }.distinct()
                    val a = track.firstOrNull { it.tMs >= e.startMs }?.tMs ?: Long.MAX_VALUE
                    val b = track.lastOrNull { it.tMs <= e.endMs }?.tMs ?: Long.MIN_VALUE
                    spans = set?.mapNotNull { sp ->
                        if (sp.startMs > later) sp
                        else sp.copy(startMs = maxOf(sp.startMs, a), endMs = minOf(sp.endMs, b)).takeIf { it.endMs > it.startMs }
                    }
                    legs.mapNotNull { l ->
                        when {
                            l.startMs > later -> l
                            l.endMs < e.startMs || l.startMs > e.endMs -> null
                            l.startMs >= e.startMs && l.endMs <= e.endMs -> l
                            else -> rebuild(l.type, maxOf(l.startMs, e.startMs), minOf(l.endMs, e.endMs), l.waitS)
                        }
                    }
                }
                is Edit.Split -> {
                    val i = find(e.tMs)
                    if (i < 0 || e.tMs <= legs[i].startMs || e.tMs >= legs[i].endMs) legs else {
                        val l = legs[i]
                        val a = rebuild(l.type, l.startMs, e.tMs, l.waitS)
                        val b = rebuild(l.type, e.tMs + 1, l.endMs)
                        legs.subList(0, i) + listOfNotNull(a, b) + legs.subList(i + 1, legs.size)
                    }
                }
                is Edit.Merge -> {
                    val i = find(e.tMs)
                    if (i < 0 || i + 1 >= legs.size) legs else {
                        val l = legs[i]
                        val m = rebuild(l.type, l.startMs, legs[i + 1].endMs, l.waitS)
                        legs.subList(0, i) + listOfNotNull(m) + legs.subList(i + 2, legs.size)
                    }
                }
                is Edit.Retype -> {
                    val i = find(e.tMs)
                    if (i < 0) legs else {
                        val l = legs[i]
                        legs.toMutableList().also { it[i] = rebuild(e.type, l.startMs, l.endMs, if (e.type == LegType.LIFT) l.waitS else 0.0) ?: l }
                    }
                }
                is Edit.Mark -> legs // done above
            }
        }
        spans?.let { list ->
            var lineS = 0.0
            legs = list.mapNotNull { sp ->
                val type = type(sp.activity)
                if (type == null) {
                    if (sp.activity == Activity.LIFT_LINE) lineS += sp.durationS
                    return@mapNotNull null
                }
                val wait = if (type == LegType.LIFT) lineS else 0.0
                lineS = 0.0
                (known[sp] ?: rebuild(type, sp.startMs, sp.endMs))?.copy(waitS = wait)
            }
        }
        val start = track.firstOrNull()?.tMs ?: s.startMs
        val end = track.lastOrNull()?.tMs ?: s.endMs
        return s.copy(startMs = start, endMs = end, legs = legs, track = track, pauses = pauses, spans = spans)
    }

    /** The kind of leg an activity is; null for those that only fill the time between legs. */
    fun type(a: Activity): LegType? = when (a) {
        Activity.SKIING -> LegType.RUN
        Activity.LIFT -> LegType.LIFT
        Activity.CLIMB -> LegType.CLIMB
        else -> null
    }

    private fun activity(t: LegType): Activity = when (t) {
        LegType.RUN -> Activity.SKIING
        LegType.LIFT -> Activity.LIFT
        LegType.CLIMB -> Activity.CLIMB
    }

    /** The segments with [m] applied: quick enough to follow a finger. */
    fun paint(spans: List<Span>, m: Edit.Mark, track: List<TrackPoint>, pauses: List<LongRange>): List<Span> {
        // Segments begin and end on recorded points, so their times and their stats agree.
        val a = nearest(track, m.startMs)
        val b = nearest(track, m.endMs)
        if (b <= a) return spans
        var out = spans
        if (m.fromMs < a) {
            val i = out.indexOfFirst { it.startMs < m.fromMs && it.endMs >= m.fromMs }
            if (i >= 0) { val p = out[i]; out = cut(out, m.fromMs, a, p.copy(endMs = maxOf(a, p.endMs)), replaces = p) }
        }
        if (m.toMs > b) {
            val i = out.indexOfFirst { it.startMs <= m.toMs && it.endMs > m.toMs }
            if (i >= 0) { val n = out[i]; out = cut(out, b, m.toMs, n.copy(startMs = minOf(b, n.startMs)), replaces = n) }
        }
        out = cut(out, a, b, Span(m.activity, a, b))
        for (p in pauses) if (out.any { it.startMs < p.last && it.endMs > p.first }) out = cut(out, p.first, p.last, null)
        return out
    }

    /** Clears [a]..[b] and puts [put] in, in place of [replaces] if given. */
    private fun cut(spans: List<Span>, a: Long, b: Long, put: Span?, replaces: Span? = null): List<Span> {
        val out = ArrayList<Span>(spans.size + 2)
        for (sp in spans) {
            if (sp === replaces) continue
            if (sp.endMs <= a || sp.startMs >= b) { out += sp; continue }
            if (sp.startMs < a) out += sp.copy(endMs = a)
            if (sp.endMs > b) out += sp.copy(startMs = b)
        }
        if (put != null) out += put
        out.sortBy { it.startMs }
        return out
    }

    /** The recorded moment closest to [t]. */
    fun nearest(track: List<TrackPoint>, t: Long): Long {
        var lo = 0; var hi = track.size
        while (lo < hi) { val m = (lo + hi) ushr 1; if (track[m].tMs < t) lo = m + 1 else hi = m }
        val after = track.getOrNull(lo)?.tMs ?: return track.last().tMs
        val before = track.getOrNull(lo - 1)?.tMs ?: return after
        return if (t - before <= after - t) before else after
    }
}
