package dev.skitracker

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The app's own raw logs, and taking them off the phone once Download/Frostbyte has the same files. */
object RawStore {
    /** Raw logs of finished days. Not demo days: they have none. */
    fun all(ctx: Context): List<File> =
        SessionStore.list(ctx).filter { !SessionStore.isRecording(it) }.flatMap { SessionStore.rawFiles(ctx, it) }

    /** Those whose every byte is also in Download/Frostbyte. Reads both, so it can take a while. */
    fun copied(ctx: Context, files: List<File>): List<File> = files.filter { RawCopy.hasSame(ctx, it) }

    /** Deletes [files], each only if its copy is still there at this moment. Returns the bytes freed. */
    fun delete(ctx: Context, files: List<File>): Long = files.sumOf { f ->
        val n = f.length()
        if (RawCopy.hasSame(ctx, f) && f.delete()) n else 0L
    }
}

private class Check(val copied: List<File>, val alone: List<File>)

/** Settings: how much room the raw logs take, and a way to get it back. Only shown once there are some. */
@Composable
internal fun RawStoreCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    val files by produceState<List<File>>(emptyList(), version) { value = withContext(Dispatchers.IO) { RawStore.all(ctx) } }
    var busy by remember { mutableStateOf<String?>(null) }
    var check by remember { mutableStateOf<Check?>(null) }
    var said by remember { mutableStateOf<String?>(null) }
    if (files.isEmpty() && said == null) return
    fun mb(l: Long) = String.format("%.0f MB", l / 1e6)
    fun logs(n: Int) = "$n raw log" + if (n == 1) "" else "s"

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Raw logs in the app")
            if (files.isNotEmpty()) Text(
                "${logs(files.size)}, ${mb(files.sumOf { it.length() })}." +
                    if (RawCopy.supported) " The app can delete its own ones when Download/Frostbyte has the same files. Days and stats stay." else " Export them from their days to keep them elsewhere.",
                color = Palette.muted, fontSize = 12.sp,
            )
            said?.let { Text(it, fontSize = 13.sp) }
            if (files.isNotEmpty() && RawCopy.supported) OutlinedButton(enabled = busy == null, onClick = {
                busy = "Comparing with the copies…"; said = null
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { RawStore.copied(ctx, files) }
                    check = Check(ok, files - ok.toSet()); busy = null
                }
            }) { Text(busy ?: "Free up space") }
        }
    }

    check?.let { c ->
        val alone = if (c.alone.isEmpty()) "" else "${logs(c.alone.size)} (${mb(c.alone.sumOf { it.length() })}) ${if (c.alone.size == 1) "has" else "have"} no full copy there."
        AlertDialog(
            onDismissRequest = { check = null },
            title = { Text(if (c.copied.isEmpty()) "No copies found" else "Delete ${logs(c.copied.size)} from the app?") },
            text = {
                Text(
                    if (c.copied.isEmpty()) "$alone Nothing can be deleted safely yet."
                    else "Frees ${mb(c.copied.sumOf { it.length() })}. The same files stay in Download/Frostbyte, checked just now. Afterwards that is their only copy." +
                        if (alone.isEmpty()) "" else " $alone Not touched.",
                )
            },
            confirmButton = {
                if (c.copied.isNotEmpty()) TextButton(onClick = {
                    check = null; busy = "Deleting…"
                    scope.launch {
                        val freed = withContext(Dispatchers.IO) { RawStore.delete(ctx, c.copied) }
                        busy = null; said = "Freed ${mb(freed)}."; version++
                    }
                }) { Text("Delete") }
                else TextButton(onClick = {
                    check = null; busy = "Copying…"
                    scope.launch {
                        withContext(Dispatchers.IO) { c.alone.forEach { RawCopy.makeWhole(ctx, it, SessionStore.rawStart(it)) } }
                        val ok = withContext(Dispatchers.IO) { RawStore.copied(ctx, c.alone) }.size
                        busy = null
                        said = if (ok == c.alone.size) "Copied to Download/Frostbyte." else "Copied $ok of ${c.alone.size}. The phone may be nearly full."
                    }
                }) { Text("Copy to Downloads") }
            },
            dismissButton = {
                Column {
                    TextButton(onClick = { check = null }) { Text("Cancel") }
                }
            },
        )
    }
}
