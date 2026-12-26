package dev.skitracker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.skitracker.core.ForgotStop

/** Things about a recording that can't wait until someone looks: with sound, unlike the running notification. */
object Alerts {
    private const val CHANNEL = "alerts"
    const val STOPPED = 2
    const val GPS = 3
    const val STORAGE = 4
    const val STILL_SKIING = 5

    private fun post(ctx: Context, id: Int, title: String, text: String, open: PendingIntent = app(ctx), more: NotificationCompat.Builder.() -> Unit = {}) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Recording problems", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "When a recording stops, loses GPS, runs out of room, or may have been forgotten"
                    enableVibration(true)
                },
            )
        }
        val n: Notification = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_ski)
            .setContentTitle(title).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH).setCategory(NotificationCompat.CATEGORY_STATUS)
            .setOnlyAlertOnce(true).setAutoCancel(false).setContentIntent(open)
            .apply(more).build()
        runCatching { nm.notify(id, n) }
    }

    private fun app(ctx: Context) = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun cancel(ctx: Context, id: Int) = ctx.getSystemService(NotificationManager::class.java).cancel(id)

    fun stopped(ctx: Context, lastMs: Long) =
        post(ctx, STOPPED, "Recording stopped at ${SessionStore.clock(lastMs)}", "Tap to open Frostbyte and go on with today. What was recorded is saved.")

    fun locationOff(ctx: Context) = post(
        ctx, GPS, "Location is off", "Your runs aren't being recorded. Tap to turn it back on.",
        PendingIntent.getActivity(ctx, 3, locationSettings(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
    )

    fun locationSettings(): Intent = Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun noGps(ctx: Context, sinceMs: Long) =
        post(ctx, GPS, "No GPS since ${SessionStore.clock(sinceMs)}", "You're moving, but the phone has no position. A pocket nearer the sky may help.")

    fun storage(ctx: Context, full: Boolean) = post(
        ctx, STORAGE, if (full) "Phone is full" else "Phone is nearly full",
        if (full) "The recording is only in memory now, and is lost if the phone goes off. Free up some space and it saves itself." else "Free up some space so the recording can go on.",
    )

    /** The day is over but couldn't all be written down. */
    fun unsaved(ctx: Context) =
        post(ctx, STORAGE, "Your ski day isn't saved yet", "The phone is full. Free up some space and it saves itself. Don't close Frostbyte before that.")

    fun stillSkiing(ctx: Context, a: ForgotStop.Ask) {
        val at = SessionStore.clock(a.sinceMs)
        post(
            ctx, STILL_SKIING, "Still skiing?",
            if (a.why == ForgotStop.Why.DRIVING) "It looks like you're driving. The recording is still on." else "Nothing has moved since $at. The recording is still on.",
        ) {
            addAction(0, "End day at $at", TrackingService.intentFor(ctx, 11, TrackingService.ACTION_STOP, a.sinceMs))
            addAction(0, "Keep going", TrackingService.intentFor(ctx, 12, TrackingService.ACTION_KEEP_GOING))
        }
    }
}
