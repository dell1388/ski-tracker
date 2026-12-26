package dev.skitracker

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.ApplicationExitInfo
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import dev.skitracker.core.SafeFile
import dev.skitracker.core.Zones
import java.io.File
import java.time.ZoneId

/**
 * Getting a recording going again after the app was killed under it. A small file says that one is
 * running and is touched every few seconds; finding it with nothing recording means it was cut off.
 *
 * Android itself restarts the recorder most of the time; an alarm, a restart of the phone, an update
 * and opening the app are the other ways back. After a longer gap, or if the app was closed on
 * purpose, it asks instead: the phone may be at home by now.
 */
object Recovery {
    private const val AUTO_MS = 30 * 60_000L
    /** How far ahead the alarm is kept: Android's own restart waits longer after every kill, up to many minutes. */
    const val ALARM_MS = 150_000L

    /** A recording that never got its Stop. [lastMs] is when it was last known to run. */
    data class Cut(val day: String, val startMs: Long, val lastMs: Long)

    private fun file(ctx: Context) = File(ctx.noBackupFilesDir, "recording")

    fun begin(ctx: Context, day: String, startMs: Long) {
        runCatching { SafeFile.write(file(ctx), "$day\n$startMs\n") }
        // Also what an earlier recording left behind when it was killed.
        for (id in listOf(Alerts.STOPPED, Alerts.GPS, Alerts.STORAGE)) Alerts.cancel(ctx, id)
        arm(ctx)
    }

    /** Still recording. */
    fun alive(ctx: Context) { file(ctx).setLastModified(System.currentTimeMillis()) }

    /** Stopped by the user, or they said the day is done. */
    fun end(ctx: Context) {
        file(ctx).delete()
        ctx.getSystemService(AlarmManager::class.java).cancel(alarm(ctx))
        Alerts.cancel(ctx, Alerts.STOPPED)
    }

    /** The recording that was cut off, if there is one. */
    fun cut(ctx: Context): Cut? {
        if (TrackingState.state.value.recording) return null
        val f = file(ctx)
        val l = runCatching { f.readText().lines() }.getOrNull() ?: return null
        return Cut(l.getOrNull(0) ?: return null, l.getOrNull(1)?.toLongOrNull() ?: return null, f.lastModified())
    }

    /** True if it should simply go on: cut off a short while ago, today, and not on purpose. */
    fun goesOn(ctx: Context, c: Cut, updated: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        return now - c.lastMs in -60_000..AUTO_MS && !Zones.isNewDay(c.startMs, now, zone) && (updated || !closedOnPurpose(ctx, c))
    }

    /** Force-stopped or closed from Android's list of running apps. */
    private fun closedOnPurpose(ctx: Context, c: Cut): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val last = runCatching {
            ctx.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(ctx.packageName, 0, 5)
                .filter { it.processName == ctx.packageName }.maxByOrNull { it.timestamp }
        }.getOrNull() ?: return false
        return last.timestamp >= c.lastMs - 15_000 &&
            (last.reason == ApplicationExitInfo.REASON_USER_REQUESTED || last.reason == ApplicationExitInfo.REASON_USER_STOPPED)
    }

    /** Picks a cut-off recording up again if it should go on, and says so if it can't. */
    fun check(ctx: Context, visible: Boolean, updated: Boolean = false) {
        val c = cut(ctx) ?: return
        // Without "Allow all the time" a recorder started from the background gets no GPS.
        if (goesOn(ctx, c, updated) && SetupStatus.read(ctx).let { it.preciseLocation && (visible || it.backgroundLocation) }) {
            val ok = runCatching {
                ContextCompat.startForegroundService(ctx, Intent(ctx, TrackingService::class.java).setAction(TrackingService.ACTION_RESUME))
            }.isSuccess
            if (ok) return
        }
        if (!visible) Alerts.stopped(ctx, c.lastMs)
    }

    private fun alarm(ctx: Context) = PendingIntent.getBroadcast(
        ctx, 0, Intent(ctx, RecoveryReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Moves the alarm ahead; it only ever goes off if the recorder is no longer there to do that. */
    fun arm(ctx: Context) {
        runCatching {
            val am = ctx.getSystemService(AlarmManager::class.java)
            val at = SystemClock.elapsedRealtime() + ALARM_MS
            // On time needs no permission of its own once the battery setting is Unrestricted.
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, alarm(ctx))
            else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, alarm(ctx))
        }
    }
}

/** The alarm, the phone starting up, and the app having been updated. */
class RecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        if (TrackingState.state.value.recording) { Recovery.arm(ctx); return }
        Recovery.check(ctx, visible = false, updated = intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED)
    }
}
