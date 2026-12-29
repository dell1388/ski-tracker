package dev.skitracker

import android.content.Context

object Settings {
    private const val PREFS = "settings"
    private const val RAW_LOG = "raw_log"
    private const val AUDIO = "audio_cues"

    /** Full-rate raw sensor logging (accelerometer, gyroscope, barometer, GPS). Off by default. */
    fun rawLog(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(RAW_LOG, false)

    fun setRawLog(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(RAW_LOG, on).apply()

    /** The name on days sent to friends, as last typed. */
    fun shareName(ctx: Context): String = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("share_name", "") ?: ""
    fun setShareName(ctx: Context, name: String) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("share_name", name).apply()

    /** Sound cues for state changes while recording. Tones by default. */
    fun audio(ctx: Context): AudioMode =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(AUDIO, null)
            ?.let { runCatching { AudioMode.valueOf(it) }.getOrNull() } ?: AudioMode.TONES

    fun setAudio(ctx: Context, mode: AudioMode) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(AUDIO, mode.name).apply()

    private const val MAP_TILES = "map_tiles"
    private const val PASS = "pass_price_"

    /** Topo map tiles behind tracks. On by default; off keeps the plain track drawing. */
    fun mapTiles(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(MAP_TILES, true)

    fun setMapTiles(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(MAP_TILES, on).apply()

    /** What the season's pass cost (any currency), or 0 if not set. */
    fun passPrice(ctx: Context, season: String): Double =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(PASS + season, 0f).toDouble()

    fun setPassPrice(ctx: Context, season: String, price: Double) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat(PASS + season, price.toFloat()).apply()

    private const val SLOPE = "slope_shading"
    private const val SAVER = "battery_saver"

    /** Steepness shading over the topo map. On by default. */
    fun slopeShading(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(SLOPE, true)

    fun setSlopeShading(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(SLOPE, on).apply()

    /** Slower GPS on lifts and breaks. On by default. */
    fun batterySaver(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(SAVER, true)

    fun setBatterySaver(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(SAVER, on).apply()
}
