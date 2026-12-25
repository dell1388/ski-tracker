package dev.skitracker

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import dev.skitracker.core.SafeCopy
import java.io.File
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

    /**
     * The copy ended early (Android's media service crashed, the phone was full for a while): writes
     * the whole log out once more beside it, from the app's own file. Blocking; call after stopping.
     */
    fun makeWhole(ctx: Context, own: File, startMs: Long) {
        if (Build.VERSION.SDK_INT < 29 || own.length() == 0L) return
        runCatching {
            open(ctx.applicationContext, startMs, "-whole").use { t ->
                own.inputStream().use { i ->
                    val buf = ByteArray(65_536)
                    while (true) { val n = i.read(buf); if (n < 0) break; t.write(buf.copyOf(n)) }
                }
                t.sync()
            }
        }
    }

    @RequiresApi(29)
    private fun open(ctx: Context, startMs: Long, suffix: String = ""): SafeCopy.Target {
        if (!hasRoom(ctx)) throw IOException("Phone nearly full")
        val name = "frostbyte-raw-" + SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(Date(startMs)) + suffix + ".bin.gz"
        val out = if (Build.VERSION.SDK_INT >= 30) byPath(name) else byHandle(ctx, name)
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

    /**
     * Android 11 and up: an ordinary file in Download, no permission needed. Making it through the media
     * library instead leaves other apps seeing a cut-off file, however complete it is on the phone.
     */
    private fun byPath(name: String): FileOutputStream {
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Frostbyte").apply { mkdirs() }
        val f = File(dir, name)
        if (!f.createNewFile()) throw IOException("$name is already there")
        return FileOutputStream(f)
    }

    /** Android 10 only lets an app into Download through the media library. */
    @RequiresApi(29)
    private fun byHandle(ctx: Context, name: String): FileOutputStream {
        val uri = ctx.contentResolver.insert(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.RELATIVE_PATH, FOLDER)
            },
        ) ?: throw IOException("No Downloads folder")
        // A bare duplicate, with the provider's own handle closed: while that one is open, Android
        // kills this app, recording and all, if its media service ever crashes.
        val fd = (ctx.contentResolver.openFileDescriptor(uri, "w") ?: throw IOException("Can't open $name")).use { it.dup() }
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
