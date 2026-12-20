package dev.skitracker

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect

/** What screen-off recording needs, checked live. */
data class SetupStatus(
    val preciseLocation: Boolean,
    val backgroundLocation: Boolean,
    val batteryUnrestricted: Boolean,
    val notifications: Boolean,
) {
    /** Recording can start at all. */
    val canRecord: Boolean get() = preciseLocation
    /** Everything for an all-day, screen-off recording. */
    val complete: Boolean get() = preciseLocation && backgroundLocation && batteryUnrestricted && notifications

    companion object {
        fun read(ctx: Context): SetupStatus {
            fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
            val pm = ctx.getSystemService(PowerManager::class.java)
            return SetupStatus(
                preciseLocation = granted(Manifest.permission.ACCESS_FINE_LOCATION),
                backgroundLocation = Build.VERSION.SDK_INT < 29 || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                batteryUnrestricted = pm.isIgnoringBatteryOptimizations(ctx.packageName),
                notifications = Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS),
            )
        }

        fun appSettings(ctx: Context) = Intent(
            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:" + ctx.packageName),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/** Live setup status that refreshes whenever the app comes back to the front. */
@Composable
fun rememberSetupStatus(): SetupStatus {
    val ctx = LocalContext.current
    var status by remember { mutableStateOf(SetupStatus.read(ctx)) }
    LifecycleResumeEffect(Unit) {
        status = SetupStatus.read(ctx)
        onPauseOrDispose { }
    }
    return status
}

/**
 * Checklist that walks through what Android needs so recording keeps going with the screen off
 * and the phone in a pocket all day.
 */
@Composable
fun SetupCard(status: SetupStatus, onChanged: () -> Unit = {}) {
    val ctx = LocalContext.current
    val foreground = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onChanged() }
    val background = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        // Android shows the "Allow all the time" choice only in settings once it's been declined.
        if (!ok) ctx.startActivity(SetupStatus.appSettings(ctx))
        onChanged()
    }

    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = if (status.complete) Palette.panel else Palette.warnPanel),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (status.complete) "Ready for screen-off recording" else "Set up screen-off recording",
                fontWeight = FontWeight.SemiBold, fontSize = 16.sp,
            )
            if (!status.complete) {
                Text(
                    "So the app keeps sampling with the phone locked in a pocket all day.",
                    color = Palette.muted, fontSize = 13.sp,
                )
            }
            SetupRow("Precise location", "Needed to record.", status.preciseLocation) {
                foreground.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }
            if (Build.VERSION.SDK_INT >= 29) {
                SetupRow(
                    "Location: Allow all the time",
                    "Keeps GPS going if Android pauses the app. Pick \"Allow all the time\".",
                    status.backgroundLocation,
                    enabled = status.preciseLocation,
                ) { background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
            }
            SetupRow(
                "Battery: unrestricted",
                "Stops battery saver from killing the recording.",
                status.batteryUnrestricted,
            ) {
                @Suppress("BatteryLife")
                val i = Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + ctx.packageName),
                )
                runCatching { ctx.startActivity(i) }.onFailure { ctx.startActivity(SetupStatus.appSettings(ctx)) }
            }
            if (Build.VERSION.SDK_INT >= 33) {
                SetupRow("Notifications", "Shows the recording and lets you stop it.", status.notifications) {
                    foreground.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                }
            }
            if (status.complete) {
                Text(
                    "Samsung, Xiaomi and some others also have their own app killers. If recording still stops, set Ski Tracker's battery to Unrestricted in app settings.",
                    color = Palette.muted, fontSize = 12.sp,
                )
                TextButton(onClick = { ctx.startActivity(SetupStatus.appSettings(ctx)) }) { Text("Open app settings") }
            }
        }
    }
}

@Composable
private fun SetupRow(title: String, why: String, done: Boolean, enabled: Boolean = true, onFix: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (done) "✓" else "•", color = if (done) Palette.good else Palette.warn, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, color = if (done) Palette.muted else Color.Unspecified)
            if (!done) Text(why, color = Palette.muted, fontSize = 12.sp)
        }
        if (!done) FilledTonalButton(onClick = onFix, enabled = enabled) { Text("Allow") }
    }
}
