package dev.skitracker

import android.content.Context

object Settings {
    private const val PREFS = "settings"
    private const val RAW_LOG = "raw_log"

    /** Full-rate raw sensor logging (accelerometer, gyroscope, barometer, GPS). Off by default. */
    fun rawLog(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(RAW_LOG, false)

    fun setRawLog(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(RAW_LOG, on).apply()
}
