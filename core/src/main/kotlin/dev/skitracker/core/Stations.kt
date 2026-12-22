package dev.skitracker.core

import java.time.Instant
import java.time.OffsetDateTime

/** A weather or snow station and how far it is from the day's track. */
data class Station(val id: String, val name: String, val lat: Double, val lon: Double, val elevationM: Double? = null) {
    fun distanceKm(lat: Double, lon: Double) = Geo.distanceM(this.lat, this.lon, lat, lon) / 1000
}

/** What one source said about the day. Null where it had nothing. */
data class Reading(
    val tempMinC: Double? = null,
    val tempMaxC: Double? = null,
    val windMaxKmh: Double? = null,
    val sky: String? = null,
    val newSnowCm: Double? = null,
    val snowDepthCm: Double? = null,
)

/**
 * National Weather Service (api.weather.gov): nearest observation station to a point, and its
 * hourly reports over the ski day. NWS keeps only the last 7 days of observations.
 */
object Nws {
    const val KEEP_DAYS = 7
    fun pointUrl(lat: Double, lon: Double) = String.format(java.util.Locale.US, "https://api.weather.gov/points/%.4f,%.4f", lat, lon)
    fun observationsUrl(station: String, fromMs: Long, toMs: Long) =
        "https://api.weather.gov/stations/$station/observations?start=${Instant.ofEpochMilli(fromMs)}&end=${Instant.ofEpochMilli(toMs)}"

    /** properties.observationStations from a /points answer. */
    fun stationsUrl(pointsJson: String): String? =
        ((Json.parse(pointsJson) as? Map<*, *>)?.get("properties") as? Map<*, *>)?.get("observationStations") as? String

    /** Stations from a /gridpoints/…/stations answer, nearest first as NWS lists them. */
    fun stations(json: String): List<Station> {
        val features = (Json.parse(json) as? Map<*, *>)?.get("features") as? List<*> ?: return emptyList()
        return features.mapNotNull { f ->
            val m = f as? Map<*, *> ?: return@mapNotNull null
            val p = m["properties"] as? Map<*, *> ?: return@mapNotNull null
            val c = (m["geometry"] as? Map<*, *>)?.get("coordinates") as? List<*> ?: return@mapNotNull null
            val id = p["stationIdentifier"] as? String ?: return@mapNotNull null
            val elev = (p["elevation"] as? Map<*, *>)?.get("value") as? Double
            Station(id, (p["name"] as? String) ?: id, c[1] as Double, c[0] as Double, elev)
        }
    }

    /** Low, high, strongest wind (gusts included) and the most-reported sky over the observations. */
    fun summarize(json: String): Reading? {
        val features = (Json.parse(json) as? Map<*, *>)?.get("features") as? List<*> ?: return null
        val temps = ArrayList<Double>(); val winds = ArrayList<Double>(); val skies = ArrayList<String>()
        for (f in features) {
            val p = (f as? Map<*, *>)?.get("properties") as? Map<*, *> ?: continue
            fun v(k: String) = (p[k] as? Map<*, *>)?.get("value") as? Double
            v("temperature")?.let { temps += it }
            v("windSpeed")?.let { winds += it }
            v("windGust")?.let { winds += it }
            (p["textDescription"] as? String)?.takeIf { it.isNotBlank() }?.let { skies += it }
        }
        if (temps.isEmpty() && winds.isEmpty() && skies.isEmpty()) return null
        return Reading(
            tempMinC = temps.minOrNull(), tempMaxC = temps.maxOrNull(), windMaxKmh = winds.maxOrNull(),
            sky = skies.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key,
        )
    }
}

/**
 * NRCS SNOTEL (AWDB REST API): automated mountain snow stations. Daily snow depth (new snow is
 * the rise since the day before) and daily high and low.
 */
object Snotel {
    const val STATIONS_URL = "https://wcc.sc.egov.usda.gov/awdbRestApi/services/v1/stations?stationTriplets=*:*:SNTL&returnForecastPointMetadata=false&returnReservoirMetadata=false&returnStationElements=false"
    fun dataUrl(triplet: String, day: String, dayBefore: String) =
        "https://wcc.sc.egov.usda.gov/awdbRestApi/services/v1/data?stationTriplets=$triplet&elements=SNWD,TMAX,TMIN&duration=DAILY&beginDate=$dayBefore&endDate=$day"

    fun stations(json: String): List<Station> = (Json.parse(json) as? List<*>).orEmpty().mapNotNull { e ->
        val m = e as? Map<*, *> ?: return@mapNotNull null
        val t = m["stationTriplet"] as? String ?: return@mapNotNull null
        val la = m["latitude"] as? Double ?: return@mapNotNull null
        val lo = m["longitude"] as? Double ?: return@mapNotNull null
        Station(t, (m["name"] as? String) ?: t, la, lo, (m["elevation"] as? Double)?.let { it * 0.3048 })
    }

    /** Snow depth and temperatures for [day] (YYYY-MM-DD); stored units are inches and °F. */
    fun reading(json: String, day: String, dayBefore: String): Reading? {
        val first = (Json.parse(json) as? List<*>)?.firstOrNull() as? Map<*, *> ?: return null
        val series = HashMap<String, Map<String, Double>>()
        for (d in (first["data"] as? List<*>).orEmpty()) {
            val m = d as? Map<*, *> ?: continue
            val code = ((m["stationElement"] as? Map<*, *>)?.get("elementCode")) as? String ?: continue
            series[code] = (m["values"] as? List<*>).orEmpty().mapNotNull { v ->
                val vm = v as? Map<*, *> ?: return@mapNotNull null
                val date = (vm["date"] as? String)?.take(10) ?: return@mapNotNull null
                val value = vm["value"] as? Double ?: return@mapNotNull null
                date to value
            }.toMap()
        }
        val depth = series["SNWD"]?.get(day)
        val before = series["SNWD"]?.get(dayBefore)
        fun f2c(f: Double?) = f?.let { (it - 32) * 5 / 9 }
        val r = Reading(
            tempMinC = f2c(series["TMIN"]?.get(day)), tempMaxC = f2c(series["TMAX"]?.get(day)),
            newSnowCm = if (depth != null && before != null) ((depth - before) * 2.54).coerceAtLeast(0.0) else null,
            snowDepthCm = depth?.let { it * 2.54 },
        )
        return r.takeIf { it != Reading() }
    }

    fun nearest(all: List<Station>, lat: Double, lon: Double, maxKm: Double = 30.0): Station? =
        all.minByOrNull { it.distanceKm(lat, lon) }?.takeIf { it.distanceKm(lat, lon) <= maxKm }
}

/** Pieces the conditions together: station readings first, the model only where they had nothing. */
object Combine {
    fun of(date: String, nws: Pair<Station, Reading>?, snotel: Pair<Station, Reading>?, model: Conditions?, lat: Double, lon: Double): Conditions? {
        val n = nws?.second; val s = snotel?.second
        fun label(st: Station) = "${st.name} (${"%.0f".format(st.distanceKm(lat, lon))} km)"
        val weatherFrom = when {
            n != null -> "NWS station ${nws.first.id} ${label(nws.first)}"
            s?.tempMaxC != null -> "SNOTEL ${label(snotel.first)}"
            model != null -> "Open-Meteo model"
            else -> null
        }
        val snowFrom = when {
            s?.snowDepthCm != null -> "SNOTEL ${label(snotel.first)}"
            model?.snowDepthCm != null -> "Open-Meteo model"
            else -> null
        }
        if (weatherFrom == null && snowFrom == null) return null
        val skyCode = if (n?.sky == null) model?.weatherCode else null
        return Conditions(
            date,
            n?.tempMinC ?: s?.tempMinC ?: model?.tempMinC,
            n?.tempMaxC ?: s?.tempMaxC ?: model?.tempMaxC,
            if (s?.snowDepthCm != null) s.newSnowCm else model?.newSnowCm,
            s?.snowDepthCm ?: model?.snowDepthCm,
            n?.windMaxKmh ?: model?.windMaxKmh,
            skyCode,
            skyText = n?.sky,
            weatherSource = weatherFrom,
            snowSource = snowFrom,
        )
    }

    @Suppress("unused")
    private fun parse(t: String) = OffsetDateTime.parse(t)
}
