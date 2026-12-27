package dev.skitracker.core

/** One GPS fix. Unknown values: altM = NaN, speed/accuracy < 0. */
data class GpsFix(
    val tMs: Long,
    val lat: Double,
    val lon: Double,
    val altM: Double = Double.NaN,
    val speedMps: Double = -1.0,
    val accuracyM: Double = -1.0,
    val vAccuracyM: Double = -1.0,
)

/** Barometer reading (already averaged to ~1 Hz by the recorder). */
data class PressureSample(val tMs: Long, val hPa: Double)

/** A detected jump: freefall from takeoff to landing, with the landing impact. */
data class Jump(val takeoffMs: Long, val landMs: Long, val landingG: Double) {
    val airtimeS: Double get() = (landMs - takeoffMs) / 1000.0
}

/** GPS fix with fused altitude and cleaned speed. */
data class TrackPoint(
    val tMs: Long,
    val lat: Double,
    val lon: Double,
    val altM: Double,
    val speedMps: Double,
)

enum class LegType { RUN, LIFT, CLIMB }

enum class AltitudeSource { BAROMETER, GPS }

data class Leg(
    val type: LegType,
    val startMs: Long,
    val endMs: Long,
    val startAltM: Double,
    val endAltM: Double,
    val distanceM: Double,
    val maxSpeedMps: Double,
    val movingS: Double,
    val jumps: List<Jump>,
    /** Lifts only: queue time since the previous leg ended (0 for the day's first lift). */
    val waitS: Double = 0.0,
) {
    val durationS: Double get() = (endMs - startMs) / 1000.0
    val verticalM: Double get() = kotlin.math.abs(startAltM - endAltM)
    /** Distance over moving time. */
    val avgSpeedMps: Double get() = if (movingS > 0) distanceM / movingS else 0.0
}

data class SessionSummary(
    val startMs: Long,
    val endMs: Long,
    val legs: List<Leg>,
    val track: List<TrackPoint>,
    val altitudeSource: AltitudeSource,
    /** Turns anywhere in the day (see TurnDetector); empty for days recorded without motion data. */
    val turns: List<Turn> = emptyList(),
    val force: ForceTrace = ForceTrace.EMPTY,
    /** Times between recordings of the same day, first to last ms. Nothing is known about them, so they count as nothing. */
    val pauses: List<LongRange> = emptyList(),
    /** Every jump long enough to count, also outside runs, so a stretch made a run by hand gets its jumps. */
    val airs: List<Jump> = emptyList(),
    /** The day's segments once some were set by hand (see [Edits]); null = worked out by [Timeline]. */
    val spans: List<Span>? = null,
    /** Every wipeout the sensors saw, also outside runs (see [WipeoutDetector] and [wipeouts]). */
    val falls: List<Wipeout> = emptyList(),
) {
    /** Turn and g-force data exists for this day. */
    val hasMotion: Boolean get() = !force.isEmpty
    val runs: List<Leg> get() = legs.filter { it.type == LegType.RUN }
    val lifts: List<Leg> get() = legs.filter { it.type == LegType.LIFT }

    val runCount: Int get() = runs.size
    val liftCount: Int get() = lifts.size
    /** When the day's first lift ride began, not the line before it; null without a lift. */
    val firstLiftMs: Long? get() = lifts.minOfOrNull { it.startMs }
    val totalVerticalM: Double get() = runs.sumOf { it.verticalM }
    val liftVerticalM: Double get() = lifts.sumOf { it.verticalM }
    val runDistanceM: Double get() = runs.sumOf { it.distanceM }
    val topSpeedMps: Double get() = runs.maxOfOrNull { it.maxSpeedMps } ?: 0.0
    val runMovingS: Double get() = runs.sumOf { it.movingS }
    val avgRunSpeedMps: Double get() = if (runMovingS > 0) runDistanceM / runMovingS else 0.0
    val runTimeS: Double get() = runs.sumOf { it.durationS }
    val liftTimeS: Double get() = lifts.sumOf { it.durationS }
    /** Time queueing for lifts. */
    val liftWaitS: Double get() = lifts.sumOf { it.waitS }
    /** First leg start to last leg end: the skiing day without time in the car or lodge before/after. */
    val activeS: Double get() {
        if (legs.isEmpty()) return 0.0
        val a = legs.first().startMs
        val b = legs.last().endMs
        return (b - a - pauses.sumOf { (minOf(it.last, b) - maxOf(it.first, a)).coerceAtLeast(0) }) / 1000.0
    }
    /** Everything else inside the active day: standing at the top, breaks, lunch. */
    val otherS: Double get() = (activeS - runTimeS - liftTimeS - liftWaitS).coerceAtLeast(0.0)
    /** Share of the active day spent actually skiing. */
    val skiingFraction: Double get() = if (activeS > 0) runTimeS / activeS else 0.0
    val totalTimeS: Double get() = (endMs - startMs) / 1000.0
    val maxAltM: Double get() = track.maxOfOrNull { it.altM } ?: Double.NaN
    val minAltM: Double get() = track.minOfOrNull { it.altM } ?: Double.NaN
    val jumps: List<Jump> get() = runs.flatMap { it.jumps }
    val jumpCount: Int get() = jumps.size
    val longestAirS: Double get() = jumps.maxOfOrNull { it.airtimeS } ?: 0.0
    val maxLandingG: Double get() = jumps.maxOfOrNull { it.landingG } ?: 0.0

    /** Falls while skiing. Lifts stop with a jolt too, so nothing outside runs counts. */
    val wipeouts: List<Wipeout> get() = falls.filter { f -> runs.any { f in it } }
    fun wipeoutsIn(leg: Leg): List<Wipeout> = falls.filter { it in leg }
    /** A run's end is where the speed ran out, which GPS can place a little before the jolt. */
    private operator fun Leg.contains(f: Wipeout) = f.tMs in startMs..endMs + 2_000

    companion object {
        fun empty(startMs: Long = 0L) =
            SessionSummary(startMs, startMs, emptyList(), emptyList(), AltitudeSource.GPS)

        /**
         * One day out of several recordings. Each was analysed by itself, so nothing (run, lift,
         * distance, turn, queue) can reach across the time between them.
         */
        fun join(parts: List<SessionSummary>): SessionSummary {
            val p = parts.filter { it.track.isNotEmpty() }.sortedBy { it.startMs }
            if (p.isEmpty()) return parts.firstOrNull() ?: empty()
            if (p.size == 1) return p[0]
            // Only a phone clock set back mid-day can make recordings overlap.
            val tidy = p.zipWithNext().all { (a, b) -> a.endMs < b.startMs }
            val force = ArrayList<Triple<Long, Float, Float>>()
            for (s in p) for (i in 0 until s.force.size) force += Triple(s.force.tMs[i], s.force.loadG[i], s.force.peakG[i])
            if (!tidy) force.sortBy { it.first }
            return SessionSummary(
                startMs = p.first().startMs,
                endMs = p.maxOf { it.endMs },
                legs = p.flatMap { it.legs }.let { l -> if (tidy) l else l.sortedBy { it.startMs } },
                track = p.flatMap { it.track }.let { t -> if (tidy) t else t.sortedBy { it.tMs } },
                altitudeSource = if (p.any { it.altitudeSource == AltitudeSource.BAROMETER }) AltitudeSource.BAROMETER else AltitudeSource.GPS,
                turns = p.flatMap { it.turns }.let { t -> if (tidy) t else t.sortedBy { it.startMs } },
                force = ForceTrace(LongArray(force.size) { force[it].first }, FloatArray(force.size) { force[it].second }, FloatArray(force.size) { force[it].third }),
                pauses = p.zipWithNext().mapNotNull { (a, b) -> if (b.startMs > a.endMs) a.endMs..b.startMs else null },
                airs = p.flatMap { it.airs },
                falls = p.flatMap { it.falls }.let { f -> if (tidy) f else f.sortedBy { it.tMs } },
            )
        }
    }
}
