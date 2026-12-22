package dev.skitracker.core

/** The part of a chart's width that is on screen, as fractions of the whole (0 = left end, 1 = right end). */
data class ZoomWindow(val start: Double = 0.0, val end: Double = 1.0) {
    val width: Double get() = end - start
    val isFull: Boolean get() = width >= 0.999

    /**
     * Zooms by [factor] (over 1 = closer). What was under [focus] (0..1 across the screen) stays
     * there, unless that would show past an end. Never narrower than [minWidth].
     */
    fun zoom(factor: Double, focus: Double, minWidth: Double): ZoomWindow {
        if (!(factor > 0) || factor.isInfinite()) return this
        val f = focus.coerceIn(0.0, 1.0)
        val w = (width / factor).coerceIn(minWidth.coerceIn(1e-9, 1.0), 1.0)
        return at(start + f * width - f * w, w)
    }

    /** Moves by [screens] widths of the screen; over 0 = towards the right end. */
    fun pan(screens: Double): ZoomWindow = at(start + screens * width, width)

    /** The value at a fraction of the whole, for a chart running from [lo] to [hi]. */
    fun range(lo: Double, hi: Double): Pair<Double, Double> = lo + start * (hi - lo) to lo + end * (hi - lo)

    companion object {
        val FULL = ZoomWindow()
        private fun at(start: Double, w: Double): ZoomWindow {
            val s = start.coerceIn(0.0, (1 - w).coerceAtLeast(0.0))
            return ZoomWindow(s, (s + w).coerceAtMost(1.0))
        }
    }
}
