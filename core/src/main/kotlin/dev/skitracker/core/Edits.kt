package dev.skitracker.core

/**
 * Hand fixes to how a day was split into runs and lifts. Each edit names a moment, not a leg
 * index, so edits still apply when the analyzer changes. Applied in order on top of the
 * analyzer's result; the raw recording is never changed.
 */
sealed class Edit {
    /**
     * Keep only [startMs]..[endMs] (drop the drive home, the walk from the car…). Says nothing about
     * what was recorded after [madeMs], when the trim was made, so a day can go on after it (0 = not known).
     */
    data class Trim(val startMs: Long, val endMs: Long, val madeMs: Long = 0) : Edit()
    /** Split the leg that contains [tMs] into two at that moment. */
    data class Split(val tMs: Long) : Edit()
    /** Join the leg that contains [tMs] with the next one. */
    data class Merge(val tMs: Long) : Edit()
    /** Make the leg that contains [tMs] a [type] (run ↔ lift). */
    data class Retype(val tMs: Long, val type: LegType) : Edit()
}

object Edits {
    fun format(edits: List<Edit>): String = edits.joinToString("\n") {
        when (it) {
            is Edit.Trim -> "trim ${it.startMs} ${it.endMs}" + if (it.madeMs > 0) " ${it.madeMs}" else ""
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
                "split" -> Edit.Split(p[1].toLong())
                "merge" -> Edit.Merge(p[1].toLong())
                "type" -> Edit.Retype(p[1].toLong(), LegType.valueOf(p[2]))
                else -> null
            }
        }.getOrNull()
    }

    /** The midpoint of a leg: a moment that names it in an edit. */
    fun at(leg: Leg): Long = (leg.startMs + leg.endMs) / 2

    fun apply(s: SessionSummary, edits: List<Edit>): SessionSummary {
        var track = s.track
        var legs = s.legs
        val jumps = s.legs.flatMap { it.jumps }
        fun rebuild(type: LegType, a: Long, b: Long, waitS: Double = 0.0) =
            SkiAnalyzer.legFrom(track, type, a, b, jumps, waitS)
        fun find(t: Long) = legs.indexOfFirst { t in it.startMs..it.endMs }

        for (e in edits) {
            legs = when (e) {
                is Edit.Trim -> {
                    val later = if (e.madeMs > 0) e.madeMs else Long.MAX_VALUE
                    track = track.filter { it.tMs in e.startMs..e.endMs || it.tMs > later }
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
            }
        }
        val start = track.firstOrNull()?.tMs ?: s.startMs
        val end = track.lastOrNull()?.tMs ?: s.endMs
        return s.copy(startMs = start, endMs = end, legs = legs, track = track)
    }
}
