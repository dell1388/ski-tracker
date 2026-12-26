package dev.skitracker

import dev.skitracker.core.LiveState as DetectedState
import dev.skitracker.core.ForgotStop
import dev.skitracker.core.SessionSummary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update as atomicUpdate

/** Live state shared between the recording service and the UI (same process). */
data class LiveState(
    val recording: Boolean = false,
    val sessionId: String? = null,
    val startMs: Long = 0L,
    val summary: SessionSummary? = null,
    val gpsFixes: Int = 0,
    val lastAccuracyM: Double = -1.0,
    val currentSpeedMps: Double = 0.0,
    val currentAltM: Double = Double.NaN,
    val hasBarometer: Boolean = false,
    val hasAccelerometer: Boolean = false,
    val rawLogging: Boolean = false,
    /** The raw log is also being written to Download/Frostbyte. */
    val rawCopy: Boolean = false,
    /** Lifts known around here for the live state; null until they have been downloaded. */
    val liftsMapped: Int? = null,
    val liveState: DetectedState = DetectedState.UNKNOWN,
    val gps: GpsTrouble = GpsTrouble.NONE,
    /** With [GpsTrouble.NO_GPS]: when the last position came in. */
    val gpsLostMs: Long = 0L,
    val storage: Storage = Storage.OK,
    /** Since when the phone sends no usable motion readings, so no turns; 0 = it does. */
    val motionLostMs: Long = 0L,
    /** The recorder thinks Stop may have been forgotten. */
    val ask: ForgotStop.Ask? = null,
    /** Stopped, but the phone is too full to write the rest of the day down. */
    val unsaved: Boolean = false,
)

enum class GpsTrouble { NONE, LOCATION_OFF, NO_GPS }

enum class Storage { OK, LOW, FULL }

object LiveLabels {
    fun of(s: DetectedState): String = when (s) {
        DetectedState.UNKNOWN -> "Starting"
        DetectedState.STILL -> "Stopped"
        DetectedState.LIFT_LINE -> "Lift line"
        DetectedState.LIFT -> "On lift"
        DetectedState.SKIING -> "Skiing"
        DetectedState.WALKING -> "Walking"
        DetectedState.BREAK -> "Break"
    }
}

object TrackingState {
    private val _state = MutableStateFlow(LiveState())
    val state: StateFlow<LiveState> = _state.asStateFlow()

    /** Set while the recording page is on screen. */
    @Volatile var watched = false
        private set
    /** Set by the recorder: brings the stats up to date now. */
    @Volatile var onWatch: (() -> Unit)? = null

    fun watch(on: Boolean) {
        watched = on
        if (on) onWatch?.invoke()
    }

    fun update(f: (LiveState) -> LiveState) {
        _state.atomicUpdate(f)
    }
}
