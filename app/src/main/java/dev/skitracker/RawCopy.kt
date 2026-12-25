package dev.skitracker

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import dev.skitracker.core.SafeCopy
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Second copy of the raw sensor log in the phone's Download/Frostbyte folder, written while
 * recording. Outside the app's own storage, so it outlives deleting the day, clearing the app's
 * data and uninstalling. Needs no permission from Android 10 on; older phones go without.
 */
object RawCopy {
    val supported = Build.VERSION.SDK_INT >= 29
    private const val FOLDER = "Download/Frostbyte"
    /** Room to leave on the phone: the recording itself must never run out because of the copy. */
    private const val MIN_FREE = 400L * 1024 * 1024

    fun hasRoom(ctx: Context): Boolean = ctx.filesDir.usableSpace > MIN_FREE

    /** Returns at once; the file is made on the copy's own thread. Null where unsupported. */
    fun start(ctx: Context, startMs: Long): SafeCopy? {
        if (Build.VERSION.SDK_INT < 29) return null
        val app = ctx.applicationContext
        return SafeCopy { open(app, startMs) }
    }

    @RequiresApi(29)
    private fun open(ctx: Context, startMs: Long): SafeCopy.Target {
        if (!hasRoom(ctx)) throw IOException("Phone nearly full")
        val name = "frostbyte-raw-" + SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(Date(startMs)) + ".bin.gz"
        val mode = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("mode", 1)
        android.util.Log.i("RAWMODE", "mode $mode")
        if (mode >= 2) {
            val f = java.io.File(android.os.Environment.getExternalStoragePublicDirectory("Download"), "Frostbyte/$name")
            f.parentFile!!.mkdirs()
            if (mode == 2) {
                val o = FileOutputStream(f)
                return object : SafeCopy.Target {
                    override fun write(b: ByteArray) = o.write(b)
                    override fun sync() = o.fd.sync()
                    override fun close() { o.close(); rescan(ctx) }
                }
            }
            return object : SafeCopy.Target {
                override fun write(b: ByteArray) = FileOutputStream(f, true).use { it.write(b); it.fd.sync() }
                override fun sync() = Unit
                override fun close() { rescan(ctx) }
            }
        }
        val uri = ctx.contentResolver.insert(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.RELATIVE_PATH, FOLDER)
            },
        ) ?: throw IOException("No Downloads folder")
        // Android 11 and up: write by path, as every other app reads. Through the provider's handle the
        // bytes land underneath that shared view, which then goes on showing a cut-off file.
        val out = (if (Build.VERSION.SDK_INT >= 30) byPath(ctx, uri) else null) ?: byHandle(ctx, uri)
        return object : SafeCopy.Target {
            override fun write(b: ByteArray) = out.write(b)
            override fun sync() = out.fd.sync()
            override fun hasRoom() = RawCopy.hasRoom(ctx)
            override fun close() {
                out.close()
                rescan(ctx)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun byPath(ctx: Context, uri: Uri): FileOutputStream? = runCatching {
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
            ?.use { c -> if (c.moveToFirst()) FileOutputStream(c.getString(0)) else null }
    }.getOrNull()

    /**
     * Keeps a bare duplicate and closes the provider's own handle: while that one is open, Android
     * kills this app, recording and all, if its media service ever crashes.
     */
    private fun byHandle(ctx: Context, uri: Uri): FileOutputStream {
        val fd = (ctx.contentResolver.openFileDescriptor(uri, "w") ?: throw IOException("Can't open $uri")).use { it.dup() }
        return ParcelFileDescriptor.AutoCloseOutputStream(fd)
    }

    /**
     * Android notes a file's size when it is made, so file pickers can show a finished log as empty.
     * Has it look again; also run when the app opens, for a recording that was killed.
     */
    fun rescan(ctx: Context) {
        if (Build.VERSION.SDK_INT < 29) return
        runCatching {
            val paths = ArrayList<String>()
            @Suppress("DEPRECATION")
            ctx.contentResolver.query(
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                arrayOf(MediaStore.MediaColumns.DATA),
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf("$FOLDER/"),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC",
            )?.use { c -> while (c.moveToNext() && paths.size < 5) c.getString(0)?.let(paths::add) }
            if (paths.isNotEmpty()) MediaScannerConnection.scanFile(ctx.applicationContext, paths.toTypedArray(), null, null)
        }
    }
}
