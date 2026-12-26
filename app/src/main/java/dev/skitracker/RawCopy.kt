package dev.skitracker

import android.content.ContentUris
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
import java.io.InputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Second copy of the raw sensor log in the phone's Download/Frostbyte folder, written while
 * recording. Outside the app's own storage, so it outlives deleting the day, clearing the app's
 * data and uninstalling. Needs no permission from Android 10 on; older phones go without.
 */
object RawCopy {
    @Suppress("DEPRECATION")
    private fun folder() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Frostbyte")

    @RequiresApi(29)
    @Suppress("FunctionName")
    private fun COLLECTION() = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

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

    /** True if Download/Frostbyte holds a file with exactly the bytes of [own], whatever its name. Blocking. */
    fun hasSame(ctx: Context, own: File): Boolean {
        if (Build.VERSION.SDK_INT < 29 || !own.isFile) return false
        val size = own.length()
        return runCatching { copies(ctx).any { (n, open) -> n == size && open()?.let { same(own.inputStream(), it) } == true } }.getOrDefault(false)
    }

    /** Size of each file in the folder, and how to read it. */
    @RequiresApi(29)
    private fun copies(ctx: Context): List<Pair<Long, () -> InputStream?>> {
        if (Build.VERSION.SDK_INT >= 30) return folder().listFiles().orEmpty().filter { it.isFile }.map { f -> f.length() to { runCatching { f.inputStream() }.getOrNull() } }
        val out = ArrayList<Pair<Long, () -> InputStream?>>()
        ctx.contentResolver.query(COLLECTION(), arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf("$FOLDER/"), null)?.use { c ->
            while (c.moveToNext()) {
                val uri = ContentUris.withAppendedId(COLLECTION(), c.getLong(0))
                // The library's own idea of the size can be out of date.
                val n = runCatching { ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull() ?: continue
                out += n to { runCatching { ctx.contentResolver.openInputStream(uri) }.getOrNull() }
            }
        }
        return out
    }

    private fun same(a: InputStream, b: InputStream): Boolean = a.buffered(65_536).use { x -> b.buffered(65_536).use { y ->
        val p = ByteArray(65_536); val q = ByteArray(65_536)
        while (true) {
            val n = x.readNBytesInto(p)
            if (n != y.readNBytesInto(q)) return false
            for (i in 0 until n) if (p[i] != q[i]) return false
            if (n < p.size) return true
        }
        @Suppress("UNREACHABLE_CODE") false
    } }

    private fun InputStream.readNBytesInto(b: ByteArray): Int {
        var at = 0
        while (at < b.size) { val n = read(b, at, b.size - at); if (n < 0) break; at += n }
        return at
    }

    @RequiresApi(29)
    private fun open(ctx: Context, startMs: Long, suffix: String = ""): SafeCopy.Target {
        if (!hasRoom(ctx)) throw IOException("Phone nearly full")
        val name = "frostbyte-raw-" + SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(Date(startMs)) + suffix + ".bin.gz"
        return if (Build.VERSION.SDK_INT >= 30) ByPath(ctx, name) else ByHandle(ctx, name)
    }

    /**
     * Android 11 and up: an ordinary file in Download, no permission needed. Making it through the media
     * library instead leaves other apps seeing a cut-off file, however complete it is on the phone.
     *
     * It is opened anew for each write (a few times a minute): Android kills any app that has a file open
     * there, recording and all, if its media service crashes. Writes then wait for the service to return.
     */
    private class ByPath(private val ctx: Context, name: String) : SafeCopy.Target {
        @Suppress("DEPRECATION")
        private val f = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Frostbyte")
            .apply { mkdirs() }.let { File(it, name) }
        private var size = 0L

        init {
            if (!f.createNewFile()) throw IOException("$name is already there")
        }

        override fun write(b: ByteArray) {
            for (attempt in 1..TRIES) {
                try {
                    if (f.length() < size) throw IOException("Copy is gone")
                    // Always from where the last good write ended, over anything a failed one left.
                    RandomAccessFile(f, "rw").use { it.seek(size); it.write(b) }
                    size += b.size
                    return
                } catch (e: IOException) {
                    if (attempt == TRIES) throw e
                    Thread.sleep(RETRY_MS)
                }
            }
        }

        override fun sync() { runCatching { RandomAccessFile(f, "rw").use { it.fd.sync() } } }
        override fun hasRoom() = RawCopy.hasRoom(ctx)
        override fun close() = rescan(ctx)
    }

    /** Android 10 only lets an app into Download through the media library. */
    @RequiresApi(29)
    private class ByHandle(private val ctx: Context, name: String) : SafeCopy.Target {
        private val out: FileOutputStream

        init {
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
            out = ParcelFileDescriptor.AutoCloseOutputStream(fd)
        }

        override fun write(b: ByteArray) = out.write(b)
        override fun sync() = out.fd.sync()
        override fun hasRoom() = RawCopy.hasRoom(ctx)
        override fun close() {
            out.close()
            rescan(ctx)
        }
    }

    private const val TRIES = 12
    private const val RETRY_MS = 5_000L

    /**
     * Android notes a file's size when it is made, so file pickers can show a finished log as empty.
     * Has it look again; also run when the app opens, for a recording that was killed.
     */
    fun rescan(ctx: Context) {
        if (Build.VERSION.SDK_INT < 29) return
        runCatching {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Frostbyte")
            // Android 10 may not list the folder, but does know this app's own files there.
            val paths = dir.list()?.sortedDescending()?.map { File(dir, it).path }?.ifEmpty { null } ?: known(ctx)
            if (paths.isNotEmpty()) MediaScannerConnection.scanFile(ctx.applicationContext, paths.take(5).toTypedArray(), null, null)
        }
    }

    @RequiresApi(29)
    private fun known(ctx: Context): List<String> {
        val out = ArrayList<String>()
        @Suppress("DEPRECATION")
        ctx.contentResolver.query(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            arrayOf(MediaStore.MediaColumns.DATA),
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf("$FOLDER/"),
            "${MediaStore.MediaColumns.DATE_ADDED} DESC",
        )?.use { c -> while (c.moveToNext()) c.getString(0)?.let(out::add) }
        return out
    }
}
