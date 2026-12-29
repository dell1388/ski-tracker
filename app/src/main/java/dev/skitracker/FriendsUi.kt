package dev.skitracker

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.DayRecord
import dev.skitracker.core.FriendDay
import dev.skitracker.core.SharedDay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What a file would hold, whose name goes on it, then Android's share sheet. */
@Composable
internal fun SendDialog(d: DayRecord, demo: Boolean, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(Settings.shareName(ctx)) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Send this day to a friend") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("They open the file with Frostbyte 0.24 or newer and can lay it over a day of their own.", fontSize = 14.sp)
                OutlinedTextField(
                    name, onValueChange = { name = it.take(SharedDay.MAX_NAME) }, singleLine = true,
                    label = { Text("Your name, as they'll see it") }, modifier = Modifier.fillMaxWidth().testTag("share name"),
                )
                Text(
                    "In the file: where you were and when, from your first lift or run to your last, with speeds, turns, jumps and wipeouts. " +
                        "Left out: everything before and after that, and places more than 150 m from your runs and lifts.",
                    color = Palette.muted, fontSize = 13.sp,
                )
                Text("Whoever has the file can see all of that, and pass it on.", color = Palette.muted, fontSize = 13.sp)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                busy = true
                Settings.setShareName(ctx, SharedDay.clean(name, SharedDay.MAX_NAME))
                scope.launch {
                    val uri = withContext(Dispatchers.IO) {
                        runCatching { FriendStore.export(ctx, d, SharedDay.clean(name, SharedDay.MAX_NAME), demo) }
                            .onFailure { android.util.Log.w("Frostbyte", "Export failed", it) }.getOrNull()
                    }
                    busy = false
                    if (uri == null) { sayFailed(ctx, "Couldn't make the file"); return@launch }
                    val send = Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    // Frostbyte takes such files too, but not from itself.
                    ctx.startActivity(
                        Intent.createChooser(send, "Send this day to a friend")
                            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(android.content.ComponentName(ctx, MainActivity::class.java))),
                    )
                    onClose()
                }
            }) { Text(if (busy) "Working…" else "Send") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

/** Asks before a file from outside is kept. */
@Composable
internal fun OpenFileDialog(uri: Uri, units: Units, onKept: (FriendDay) -> Unit, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var got by remember(uri) { mutableStateOf<FriendStore.Incoming?>(null) }
    var bad by remember(uri) { mutableStateOf<String?>(null) }
    LaunchedEffect(uri) {
        val r = withContext(Dispatchers.IO) {
            try { Result.success(FriendStore.check(ctx, uri)) } catch (e: Exception) { Result.failure(e) } catch (e: OutOfMemoryError) { Result.failure(SharedDay.Bad("The file is too big for this phone.")) }
        }
        r.onSuccess { got = it }.onFailure { bad = (it as? SharedDay.Bad)?.message ?: "The file couldn't be read." }
    }
    val f = got?.friend
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (bad != null) "Can't open that" else if (f == null) "Opening…" else "${FriendStore.nameOf(f)}'s ski day") },
        text = {
            if (bad != null) Text(bad!!)
            else if (f != null) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(SessionStore.title(f.day.summary.startMs, f.day.zone) + if (f.demo) " · demo" else "")
                f.day.area?.let { Text(it) }
                Text(dayLine(f, units), color = Palette.muted, fontSize = 14.sp)
                Text("It goes under Friends and never counts in your own days or season.", color = Palette.muted, fontSize = 13.sp)
            }
        },
        confirmButton = {
            if (f != null) TextButton(onClick = {
                val ok = runCatching { FriendStore.keep(ctx, got!!) }.isSuccess
                if (ok) onKept(f) else { sayFailed(ctx, "Couldn't save it"); onClose() }
            }) { Text("Add and compare") }
            else if (bad != null) TextButton(onClick = onClose) { Text("OK") }
        },
        dismissButton = { if (bad == null) TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

private fun dayLine(f: FriendDay, units: Units): String = f.day.summary.let { s ->
    "${s.runCount} runs · ${units.alt(s.totalVerticalM)} · top ${units.speed(s.topSpeedMps)}"
}

@Composable
internal fun FriendCard(f: FriendDay, units: Units, onRemove: (() -> Unit)? = null, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(FriendStore.nameOf(f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Text(listOfNotNull(SessionStore.title(f.day.summary.startMs, f.day.zone), f.day.area, "demo".takeIf { f.demo }).joinToString(" · "), color = Palette.muted, fontSize = 13.sp)
                Text(dayLine(f, units), fontSize = 14.sp)
            }
            if (onRemove != null) TextButton(onClick = onRemove) { Text("Remove", color = Palette.muted) }
        }
    }
}

/** Friends' days, apart from your own. */
@Composable
internal fun FriendsList(units: Units, version: Int, onOpenFile: (Uri) -> Unit, onCompare: (FriendDay) -> Unit) {
    val ctx = LocalContext.current
    var changed by remember { mutableIntStateOf(0) }
    val days by produceState<List<FriendDay>?>(null, version, changed) { value = withContext(Dispatchers.IO) { FriendStore.list(ctx) } }
    var removing by remember { mutableStateOf<FriendDay?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(onOpenFile) }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { OutlinedButton(onClick = { runCatching { pick.launch(arrayOf("*/*")) } }, modifier = Modifier.fillMaxWidth()) { Text("Open a file from a friend") } }
        if (days?.isEmpty() == true) item {
            Text("No friends' days yet. A friend opens one of their days in Frostbyte, taps Send to a friend, and you open the file here or from the message.", color = Palette.muted, fontSize = 14.sp)
        }
        if (!days.isNullOrEmpty()) item { Text("Tap a day to compare it with yours.", color = Palette.muted, fontSize = 13.sp) }
        items(days.orEmpty(), key = { it.day.id }) { f -> FriendCard(f, units, onRemove = { removing = f }) { onCompare(f) } }
    }
    removing?.let { f ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${FriendStore.nameOf(f)}'s day?") },
            text = { Text("It goes from this phone. ${FriendStore.nameOf(f)} still has it and can send it again.") },
            confirmButton = { TextButton(onClick = { FriendStore.delete(ctx, f.day.id); removing = null; changed++ }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }
}
