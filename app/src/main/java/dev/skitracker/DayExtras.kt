package dev.skitracker

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas as ACanvas
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import dev.skitracker.core.LegTrails
import dev.skitracker.core.LegType
import dev.skitracker.core.SessionSummary
import kotlinx.coroutines.delay
import java.io.File

// ---- replay -------------------------------------------------------------------------------

/** What the skier was doing at [t]: "Run 3 · Schoolmarm", "Peru Express", "Lift line", "Walking"… */
internal fun doing(s: SessionSummary, spans: List<dev.skitracker.core.Span>, trails: List<LegTrails?>?, t: Long): String {
    var run = 0
    for ((i, leg) in s.legs.withIndex()) {
        if (leg.type == LegType.RUN) run++
        if (t in leg.startMs..leg.endMs) {
            val name = trails?.getOrNull(i)?.label
            return when (leg.type) {
                LegType.RUN -> "Run $run" + (name?.let { " · $it" } ?: "")
                LegType.LIFT -> name ?: "Lift"
                LegType.CLIMB -> "Hiking up"
            }
        }
    }
    return dev.skitracker.core.Timeline.at(spans, t)?.label ?: if (s.pauses.any { t in it }) "Not recording" else "Standing"
}

/** The day's map with a slider (and play) that moves a dot through the day. */
@Composable
internal fun DayReplay(id: String, s: SessionSummary, trails: List<LegTrails?>?, units: Units) {
    if (s.track.size < 2) return
    val t0 = s.track.first().tMs
    val span = (s.track.last().tMs - t0).coerceAtLeast(1)
    var frac by remember(id) { mutableStateOf(0f) }
    var active by remember(id) { mutableStateOf(false) }
    var playing by remember(id) { mutableStateOf(false) }
    var speed by remember { mutableStateOf(60) }
    val t = t0 + (frac * span).toLong()
    val p = if (active) pointAt(s, t) else null
    val spans = remember(s) { dev.skitracker.core.Timeline.of(s) }

    LaunchedEffect(playing, speed) {
        while (playing) {
            delay(50)
            frac = (frac + 50f * speed / span).coerceAtMost(1f)
            if (frac >= 1f) playing = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        TrackMap(s, id, marker = p, title = if (active) "Replay" else "Map")
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                if (p != null) {
                    Text("${dayClock(t)} · ${doing(s, spans, trails, t)}", fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Text("${units.speed(p.speedMps)} · ${units.alt(p.altM)}", color = Palette.muted, fontSize = 14.sp)
                } else {
                    Text("Replay the day: drag or press play", color = Palette.muted, fontSize = 14.sp)
                }
                Slider(value = frac, onValueChange = { frac = it; active = true; playing = false })
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(onClick = {
                        active = true
                        if (frac >= 1f) frac = 0f
                        playing = !playing
                    }) { Text(if (playing) "Pause" else "Play") }
                    for (x in listOf(60, 300, 900)) {
                        FilterChip(selected = speed == x, onClick = { speed = x }, label = { Text("${x}×") })
                    }
                }
            }
        }
    }
}

// ---- share card ---------------------------------------------------------------------------

internal enum class ShareStat(val label: String) {
    RUNS("Runs"), VERTICAL("Vertical"), TOP("Top speed"), AVG("Avg speed"), DISTANCE("Distance"),
    LIFTS("Lifts"), PEAK("Peak"), SKIING("Time skiing"), AIR("Best air"),
}

private fun statValue(st: ShareStat, s: SessionSummary, u: Units): String = when (st) {
    ShareStat.RUNS -> "${s.runCount}"
    ShareStat.VERTICAL -> u.alt(s.totalVerticalM)
    ShareStat.TOP -> u.speed(s.topSpeedMps)
    ShareStat.AVG -> u.speed(s.avgRunSpeedMps)
    ShareStat.DISTANCE -> u.dist(s.runDistanceM)
    ShareStat.LIFTS -> "${s.liftCount}"
    ShareStat.PEAK -> u.alt(s.maxAltM)
    ShareStat.SKIING -> Units.duration(s.runTimeS)
    ShareStat.AIR -> if (s.jumpCount > 0) "%.2f s".format(s.longestAirS) else "–"
}

/** Pick stats, then share an image of the day: title, track, the stats. */
@Composable
internal fun ShareDialog(s: SessionSummary, area: String?, units: Units, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val zone = LocalDayZone.current
    var picked by remember { mutableStateOf(setOf(ShareStat.RUNS, ShareStat.VERTICAL, ShareStat.TOP, ShareStat.DISTANCE)) }
    var withMap by remember { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Share the day") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = withMap, onCheckedChange = { withMap = it }); Text("Map of the day")
                }
                for (st in ShareStat.entries) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = st in picked, onCheckedChange = { picked = if (it) picked + st else picked - st })
                        Text("${st.label} · ${statValue(st, s, units)}")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val uri = runCatching { shareImage(ctx, s, area, units, ShareStat.entries.filter { it in picked }, withMap, zone) }
                    .getOrElse { sayFailed(ctx, "Couldn't make the picture"); return@TextButton }
                val send = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                ctx.startActivity(Intent.createChooser(send, "Share the day"))
                onClose()
            }) { Text("Share") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

private fun shareImage(ctx: Context, s: SessionSummary, area: String?, u: Units, stats: List<ShareStat>, withMap: Boolean, zone: java.time.ZoneId?): android.net.Uri {
    val w = 1080
    val rows = (stats.size + 1) / 2
    val mapH = if (withMap) 900 else 0
    val h = 260 + mapH + rows * 170 + 110
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val c = ACanvas(bmp)
    c.drawColor(Palette.bg.toArgb())
    fun paint(color: Color, size: Float, bold: Boolean = false) = Paint().apply {
        isAntiAlias = true; this.color = color.toArgb(); textSize = size; if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    c.drawText(SessionStore.longDay(s.startMs, zone), 60f, 120f, paint(Color.White, 54f, true))
    c.drawText(area ?: "A day on the mountain", 60f, 190f, paint(Palette.muted, 40f))
    var y = 240f
    if (withMap && s.track.size >= 2) {
        val pts = s.track
        val z = 0.0
        val xs = pts.map { Mercator.x(it.lon, z) }; val ys = pts.map { Mercator.y(it.lat, z) }
        val minX = xs.min(); val maxX = xs.max(); val minY = ys.min(); val maxY = ys.max()
        val box = mapH - 60f
        val scale = minOf((w - 120) / (maxX - minX).coerceAtLeast(1e-12), box / (maxY - minY).coerceAtLeast(1e-12))
        val ox = (w - (maxX - minX) * scale) / 2; val oy = y + 30 + (box - (maxY - minY) * scale) / 2
        val panel = Paint().apply { color = Palette.panel.toArgb() }
        c.drawRoundRect(40f, y, w - 40f, y + mapH, 36f, 36f, panel)
        fun draw(from: Long, to: Long, color: Color, width: Float) {
            val seg = pts.indices.filter { pts[it].tMs in from..to }
            if (seg.size < 2) return
            val path = android.graphics.Path()
            seg.forEachIndexed { k, i ->
                val px = (ox + (xs[i] - minX) * scale).toFloat(); val py = (oy + (ys[i] - minY) * scale).toFloat()
                if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            c.drawPath(path, Paint().apply {
                isAntiAlias = true; style = Paint.Style.STROKE; strokeWidth = width; this.color = color.toArgb()
                strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
            })
        }
        for (leg in s.legs) {
            if (leg.type == LegType.RUN) draw(leg.startMs, leg.endMs, Palette.run, 9f) else draw(leg.startMs, leg.endMs, Palette.lift, 5f)
        }
        y += mapH + 40
    } else y += 20
    stats.forEachIndexed { i, st ->
        val x = if (i % 2 == 0) 60f else w / 2f + 20
        val yy = y + (i / 2) * 170f
        c.drawText(st.label, x, yy + 50, paint(Palette.muted, 36f))
        c.drawText(statValue(st, s, u), x, yy + 125, paint(Color.White, 64f, true))
    }
    c.drawText("Frostbyte", 60f, h - 50f, paint(Palette.accent, 34f, true))
    val f = File(SessionStore.exports(ctx), "ski-day-" + dev.skitracker.core.Zones.date(s.startMs, zone ?: java.time.ZoneId.systemDefault()) + ".png")
    f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    return FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
}
