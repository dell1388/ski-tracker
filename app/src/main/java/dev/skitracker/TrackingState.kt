package dev.skitracker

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
)

object TrackingState {
    private val _state = MutableStateFlow(LiveState())
    val state: StateFlow<LiveState> = _state.asStateFlow()

    fun update(f: (LiveState) -> LiveState) {
        _state.atomicUpdate(f)
    }
}
