package dev.skitracker.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Calendar questions about recordings. */
object Zones {
    fun date(ms: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()

    fun parse(id: String?): ZoneId? = id?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { ZoneId.of(it) }.getOrNull() }

    /** A day still being recorded at this hour of a later date is over; before it, a late night still belongs to it. */
    const val NEW_DAY_HOUR = 4

    /** True once a recording that began at [startMs] has run into a new day. */
    fun isNewDay(startMs: Long, nowMs: Long, zone: ZoneId): Boolean {
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        return now.toLocalDate() > date(startMs, zone) && now.hour >= NEW_DAY_HOUR
    }
}
