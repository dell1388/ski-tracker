package dev.skitracker

import android.content.Context
import java.util.Locale
import kotlin.math.roundToInt

class Units(val imperial: Boolean) {
    fun alt(m: Double): String =
        if (m.isNaN()) "–"
        else if (imperial) String.format(Locale.US, "%,d ft", (m * 3.28084).roundToInt())
        else String.format(Locale.US, "%,d m", m.roundToInt())

    fun dist(m: Double): String =
        if (imperial) String.format(Locale.US, "%.1f mi", m / 1609.344)
        else String.format(Locale.US, "%.1f km", m / 1000)

    fun speed(mps: Double): String =
        if (imperial) String.format(Locale.US, "%.1f mph", mps * 2.236936)
        else String.format(Locale.US, "%.1f km/h", mps * 3.6)

    companion object {
        private const val PREFS = "settings"
        private const val KEY = "imperial"

        fun fromPrefs(ctx: Context) =
            Units(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, true))

        fun save(ctx: Context, imperial: Boolean) =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, imperial).apply()

        fun duration(seconds: Double): String {
            val s = seconds.roundToInt().coerceAtLeast(0)
            val h = s / 3600
            val m = (s % 3600) / 60
            val sec = s % 60
            return when {
                h > 0 -> String.format(Locale.US, "%dh %02dm", h, m)
                m > 0 -> String.format(Locale.US, "%dm %02ds", m, sec)
                else -> "${sec}s"
            }
        }
    }
}
