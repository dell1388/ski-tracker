package dev.skitracker

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import java.time.ZoneId

/** The time zone of the day on screen; null outside a day, and for days that didn't note theirs. */
internal val LocalDayZone = compositionLocalOf<ZoneId?> { null }

/** A time on the day on screen. */
@Composable @ReadOnlyComposable
internal fun dayClock(ms: Long): String = SessionStore.clock(ms, LocalDayZone.current)

/** Tells about a share or save that didn't work, which on a phone is nearly always for want of room. */
internal fun sayFailed(ctx: Context, what: String) =
    Toast.makeText(ctx, "$what. Is the phone full?", Toast.LENGTH_LONG).show()
