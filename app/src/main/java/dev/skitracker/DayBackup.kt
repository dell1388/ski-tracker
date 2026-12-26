package dev.skitracker

import android.app.backup.BackupAgent
import android.app.backup.BackupDataInput
import android.app.backup.BackupDataOutput
import android.app.backup.FullBackupDataOutput
import android.os.Build
import android.os.ParcelFileDescriptor
import dev.skitracker.core.DayArchive
import java.io.File

/**
 * What Android's own backup keeps of Frostbyte. It allows an app 25 MB and drops everything beyond
 * that, so days go in packed, newest first, without raw logs and map tiles. Moving to a new phone
 * directly has no such limit and takes everything.
 */
class DayBackup : BackupAgent() {

    private fun archive() = File(File(filesDir, "backup").apply { mkdirs() }, "days.zip")

    override fun onFullBackup(data: FullBackupDataOutput) {
        val toNewPhone = Build.VERSION.SDK_INT >= 28 && data.transportFlags and FLAG_DEVICE_TO_DEVICE_TRANSFER != 0
        if (toNewPhone) { super.onFullBackup(data); return }
        val zip = archive()
        try {
            val quota = data.quota.takeIf { it in 1..Int.MAX_VALUE } ?: DEFAULT_QUOTA
            val small = listOf("segments.txt", "lifts.txt").map { File(filesDir, it) }.filter { it.isFile }
            val prefs = File(dataDir, "shared_prefs").listFiles().orEmpty().filter { it.isFile }
            // Room for the small files and for what wraps each one.
            val room = quota * 9 / 10 - (small + prefs).sumOf { it.length() + 2_048 } - 100_000
            val n = DayArchive.pack(File(filesDir, "sessions"), zip, room)
            android.util.Log.i("Frostbyte", "Backup: $n days, ${zip.length()} bytes of $quota")
            for (f in prefs + small + zip) fullBackupFile(f, data)
        } finally {
            zip.delete()
        }
    }

    override fun onRestoreFinished() {
        val zip = archive()
        if (!zip.exists()) return // from before 0.22: Android put the days back itself
        runCatching { val n = zip.inputStream().use { DayArchive.unpack(it, File(filesDir, "sessions")) }; android.util.Log.i("Frostbyte", "Restored $n files") }
        zip.delete()
    }

    // The older way of backing up, which this app doesn't use.
    override fun onBackup(oldState: ParcelFileDescriptor?, data: BackupDataOutput?, newState: ParcelFileDescriptor?) = Unit
    override fun onRestore(data: BackupDataInput?, appVersionCode: Int, newState: ParcelFileDescriptor?) = Unit

    private companion object { const val DEFAULT_QUOTA = 25L * 1024 * 1024 }
}
