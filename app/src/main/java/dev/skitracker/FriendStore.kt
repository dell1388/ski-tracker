package dev.skitracker

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import dev.skitracker.core.DayRecord
import dev.skitracker.core.FriendDay
import dev.skitracker.core.LastOnes
import dev.skitracker.core.SafeFile
import dev.skitracker.core.SharedDay
import dev.skitracker.core.Zones
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Days friends sent, in files/friends/ as they came (see [SharedDay]). Never in sessions/, so
 * nothing that goes through your own days (lists, season, heat map, backup) can meet one.
 */
object FriendStore {
    private val cache = LastOnes<FriendDay>(2)
    private val heads = ConcurrentHashMap<String, FriendDay>()

    private fun root(ctx: Context) = File(ctx.filesDir, "friends")
    private fun file(ctx: Context, id: String) = File(root(ctx), "$id.${SharedDay.EXTENSION}")

    fun nameOf(f: FriendDay): String = f.name.ifEmpty { "Friend" }

    /** Everyone's days, newest first, without their tracks. Blocking. A file that went bad is left out. */
    fun list(ctx: Context): List<FriendDay> =
        root(ctx).listFiles { f -> f.name.endsWith("." + SharedDay.EXTENSION) }.orEmpty().mapNotNull { f ->
            val id = f.name.removeSuffix("." + SharedDay.EXTENSION)
            heads[id] ?: runCatching { f.inputStream().use { SharedDay.read(it, id, track = false) } }.getOrNull()?.also { heads[id] = it }
        }.sortedByDescending { it.day.summary.startMs }

    /** The whole day. Blocking; null if it's gone. */
    fun load(ctx: Context, id: String): FriendDay? = cache[id] ?: SessionStore.heavy {
        runCatching { file(ctx, id).inputStream().use { SharedDay.read(it, id) } }.getOrNull()
    }?.also { cache[id] = it }

    class Incoming(val bytes: ByteArray, val friend: FriendDay)

    /** Reads and checks a file somebody sent, without keeping it. Blocking; throws [SharedDay.Bad]. */
    fun check(ctx: Context, uri: Uri): Incoming {
        // Other apps hand files over as content://. A path could point into this app's own storage.
        if (uri.scheme != "content") throw SharedDay.Bad("That file can't be opened from there. Save it first, then use Open a file.")
        val bytes = try {
            (ctx.contentResolver.openInputStream(uri) ?: throw IOException("nothing there")).use { i ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(65_536)
                while (true) {
                    val n = i.read(buf)
                    if (n < 0) break
                    if (out.size() + n > SharedDay.MAX_FILE) throw SharedDay.Bad("The file is too big to be a ski day.")
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (e: SharedDay.Bad) { throw e } catch (e: Exception) { throw SharedDay.Bad("The file couldn't be read. Save it first, then use Open a file.") }
        val f = SessionStore.heavy { SharedDay.read(ByteArrayInputStream(bytes), "") }
        // The same day from the same friend again takes the place of the first.
        val id = "${f.day.summary.startMs}-${Integer.toHexString(f.name.lowercase().hashCode())}"
        return Incoming(bytes, FriendDay(f.name, f.day.copy(id = id), f.demo))
    }

    /** Throws if the phone is full. */
    fun keep(ctx: Context, i: Incoming) {
        val id = i.friend.day.id
        SafeFile.write(file(ctx, id), i.bytes)
        heads.remove(id)
        cache[id] = i.friend
    }

    fun delete(ctx: Context, id: String) {
        file(ctx, id).delete()
        heads.remove(id)
        cache.remove(id)
    }

    /** Writes [d] as a file to send and returns a shareable content:// Uri. Blocking. */
    fun export(ctx: Context, d: DayRecord, name: String, demo: Boolean): Uri {
        val date = Zones.date(d.summary.startMs, d.zoneOrHere)
        val who = name.filter { it.isLetterOrDigit() }.take(20)
        val f = File(SessionStore.exports(ctx), listOf("ski-day", who, "$date").filter { it.isNotEmpty() }.joinToString("-") + "." + SharedDay.EXTENSION)
        f.outputStream().use { SharedDay.write(it, d, name, demo) }
        // What a friend's phone would refuse is better found out here.
        f.inputStream().use { SharedDay.read(it, "") }
        return FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    }

    /** A file another app asked to open, until the page has dealt with it. */
    val asked = MutableStateFlow<Uri?>(null)
}
