package dev.skitracker.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Weather and snow for a ski day, from Open-Meteo. Metric inside; the app converts. */
data class Conditions(
    val date: String,
    val tempMinC: Double?,
    val tempMaxC: Double?,
    /** Snowfall on the day and the day before. */
    val newSnowCm: Double?,
    val snowDepthCm: Double?,
    val windMaxKmh: Double?,
    val weatherCode: Int?,
    /** Sky as a station reported it (NWS); otherwise from [weatherCode]. */
    val skyText: String? = null,
    /** Where the sky, temperature and wind came from, and where the snow came from. */
    val weatherSource: String? = null,
    val snowSource: String? = null,
) {
    val sky: String get() = skyText ?: describe(weatherCode)

    companion object {
        fun describe(code: Int?): String = when (code) {
            null -> "–"
            0 -> "Clear"
            1, 2 -> "Partly cloudy"
            3 -> "Overcast"
            45, 48 -> "Fog"
            51, 53, 55, 56, 57 -> "Drizzle"
            61, 63, 65, 66, 67, 80, 81, 82 -> "Rain"
            71, 73, 75, 77, 85, 86 -> "Snow"
            95, 96, 99 -> "Thunderstorm"
            else -> "–"
        }
    }
}

object Weather {
    /** Open-Meteo request for the day (and the day before, for new snow) at a point. */
    fun url(lat: Double, lon: Double, dayMs: Long, nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        val day = Instant.ofEpochMilli(dayMs).atZone(zone).toLocalDate()
        val age = java.time.temporal.ChronoUnit.DAYS.between(day, Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate())
        // Recent days come from the forecast API (archive lags ~5 days); older from the archive.
        val host = if (age <= 60) "https://api.open-meteo.com/v1/forecast" else "https://archive-api.open-meteo.com/v1/archive"
        return String.format(
            java.util.Locale.US,
            "%s?latitude=%.4f&longitude=%.4f&start_date=%s&end_date=%s&timezone=auto" +
                "&daily=temperature_2m_max,temperature_2m_min,snowfall_sum,wind_speed_10m_max,weather_code&hourly=snow_depth",
            host, lat, lon, day.minusDays(1), day,
        )
    }

    fun parse(json: String): Conditions? {
        val root = Json.parse(json) as? Map<*, *> ?: return null
        val daily = root["daily"] as? Map<*, *> ?: return null
        val dates = (daily["time"] as? List<*>)?.map { it as String } ?: return null
        if (dates.isEmpty()) return null
        fun col(name: String) = (daily[name] as? List<*>)?.map { it as? Double }
        val k = dates.size - 1 // the ski day; index k-1 is the day before
        val snow = col("snowfall_sum")
        val newSnow = snow?.let { s -> listOfNotNull(s.getOrNull(k), s.getOrNull(k - 1)).takeIf { it.isNotEmpty() }?.sum() }
        val hourly = root["hourly"] as? Map<*, *>
        val htimes = (hourly?.get("time") as? List<*>)?.map { it as String }
        val depth = (hourly?.get("snow_depth") as? List<*>)?.map { it as? Double }
        val noon = htimes?.indexOf(dates[k] + "T12:00") ?: -1
        val depthM = if (noon >= 0) depth?.getOrNull(noon) else depth?.lastOrNull { it != null }
        return Conditions(
            dates[k], col("temperature_2m_min")?.getOrNull(k), col("temperature_2m_max")?.getOrNull(k),
            newSnow, depthM?.let { it * 100 }, col("wind_speed_10m_max")?.getOrNull(k),
            col("weather_code")?.getOrNull(k)?.toInt(),
        )
    }

    fun format(c: Conditions): String = listOf(c.date, c.tempMinC, c.tempMaxC, c.newSnowCm, c.snowDepthCm, c.windMaxKmh, c.weatherCode,
        c.skyText, c.weatherSource, c.snowSource).joinToString("\t") { it?.toString()?.replace("\t", " ") ?: "" }

    fun read(text: String): Conditions? = runCatching {
        val p = text.trimEnd('\n').split("\t")
        fun d(i: Int) = p.getOrNull(i)?.takeIf { it.isNotEmpty() }?.toDouble()
        fun t(i: Int) = p.getOrNull(i)?.takeIf { it.isNotEmpty() }
        Conditions(p[0], d(1), d(2), d(3), d(4), d(5), t(6)?.toInt(), t(7), t(8), t(9))
    }.getOrNull()

    @Suppress("unused")
    private fun LocalDate.iso() = toString()
}
