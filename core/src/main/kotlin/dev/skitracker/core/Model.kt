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
) {
    val runs: List<Leg> get() = legs.filter { it.type == LegType.RUN }
    val lifts: List<Leg> get() = legs.filter { it.type == LegType.LIFT }

    val runCount: Int get() = runs.size
    val liftCount: Int get() = lifts.size
    val totalVerticalM: Double get() = runs.sumOf { it.verticalM }
    val liftVerticalM: Double get() = lifts.sumOf { it.verticalM }
    val runDistanceM: Double get() = runs.sumOf { it.distanceM }
    val topSpeedMps: Double get() = runs.maxOfOrNull { it.maxSpeedMps } ?: 0.0
    val runMovingS: Double get() = runs.sumOf { it.movingS }
    val avgRunSpeedMps: Double get() = if (runMovingS > 0) runDistanceM / runMovingS else 0.0
    val runTimeS: Double get() = runs.sumOf { it.durationS }
    val liftTimeS: Double get() = lifts.sumOf { it.durationS }
    val totalTimeS: Double get() = (endMs - startMs) / 1000.0
    val maxAltM: Double get() = track.maxOfOrNull { it.altM } ?: Double.NaN
    val minAltM: Double get() = track.minOfOrNull { it.altM } ?: Double.NaN
    val jumps: List<Jump> get() = runs.flatMap { it.jumps }
    val jumpCount: Int get() = jumps.size
    val longestAirS: Double get() = jumps.maxOfOrNull { it.airtimeS } ?: 0.0
    val maxLandingG: Double get() = jumps.maxOfOrNull { it.landingG } ?: 0.0

    companion object {
        fun empty(startMs: Long = 0L) =
            SessionSummary(startMs, startMs, emptyList(), emptyList(), AltitudeSource.GPS)
    }
}
