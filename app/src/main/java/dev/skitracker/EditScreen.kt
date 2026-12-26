package dev.skitracker

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.Activity
import dev.skitracker.core.Editing
import dev.skitracker.core.Edits
import dev.skitracker.core.Insights
import dev.skitracker.core.LegType
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.Span
import dev.skitracker.core.TrackPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

@Composable
private fun clockS(ms: Long): String = SessionStore.clockS(ms, LocalDayZone.current)

/** "Run 3" for skiing, the state's name for the rest. */
private fun names(spans: List<Span>): List<String> {
    var run = 0
    return spans.map { if (it.activity == Activity.SKIING) "Run ${++run}" else it.activity.label }
}

/**
 * Edit what a day was split into, on a screen of its own: pick any segment, drag its ends or nudge
 * them, make it any state, split it or join it. Every change is saved as it's made and can be
 * undone; the recording itself is never changed.
 */
@Composable
internal fun EditScreen(id: String, units: Units, onDone: () -> Unit) {
    val ctx = LocalContext.current
    CompositionLocalProvider(LocalDayZone provides SessionStore.zone(ctx, id)) { Edit(id, units, onDone) }
}

@Composable
private fun Edit(id: String, units: Units, onDone: () -> Unit) {
    BackHandler { onDone() }
    val ctx = LocalContext.current
    var state by remember(id) { mutableStateOf<Editing?>(null) }
    LaunchedEffect(id) {
        if (state == null) state = withContext(Dispatchers.IO) { Editing.of(SessionStore.loadUnedited(ctx, id), SessionStore.edits(ctx, id)) }
    }
    val e = state
    fun go(next: Editing) {
        val old = state ?: return
        // What's on screen is what's saved.
        if (next.edits != old.edits) runCatching { SessionStore.saveEdits(ctx, id, next.edits) }.onFailure { sayFailed(ctx, "Couldn't save that change"); return }
        state = next
    }

    Surface(Modifier.fillMaxSize(), color = Palette.bg, contentColor = Color.White) { Column(Modifier.safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onDone) { Text("← Done") }
            Text("Edit segments", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (e != null) {
                TextButton(onClick = { go(e.reset()) }, enabled = e.edits.isNotEmpty()) { Text("Reset") }
                TextButton(onClick = { go(e.undo()) }, enabled = e.edits.isNotEmpty()) { Text("Undo") }
            }
        }
        when {
            e == null -> Text("Loading…", color = Color.Gray, modifier = Modifier.padding(16.dp))
            e.segments.isEmpty() -> Text("Nothing recorded to edit.", color = Color.Gray, modifier = Modifier.padding(16.dp))
            else -> Editor(e, units, ::go)
        }
    } }
}

@Composable
private fun Editor(e: Editing, units: Units, go: (Editing) -> Unit) {
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val names = remember(e) { names(e.segments) }
    /** Where the moved end is, for the dot on the map. */
    var spot by remember { mutableStateOf<Long?>(null) }
    val span = e.span

    fun pick(next: Editing) { spot = null; go(next); scope.launch { list.scrollToItem(0) } }

    val head: @Composable () -> Unit = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DayStrip(e, onPick = { pick(e.pickAt(it)) })
        SegmentChart(e, onPick = { pick(e.pickAt(it)) }, onMoving = { spot = it }, onStart = { go(e.moveStart(it)); spot = null }, onEnd = { go(e.moveEnd(it)); spot = null })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Arrow("‹", "Previous segment", e.picked > 0) { pick(e.pick(e.picked - 1)) }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(12.dp).clip(CircleShape).background(activityColor(span.activity)))
                    Text("  ${names[e.picked]}", fontWeight = FontWeight.SemiBold, fontSize = 18.sp, modifier = Modifier.testTag("picked"))
                }
                Text(about(e.day, span, units), color = Palette.muted, fontSize = 13.sp, maxLines = 1)
            }
            Arrow("›", "Next segment", e.picked < e.segments.size - 1) { pick(e.pick(e.picked + 1)) }
        }
    } }

    // The graph stays put while the rest scrolls, unless the phone is on its side.
    val low = LocalConfiguration.current.screenHeightDp < 520
    if (!low) Box(Modifier.padding(horizontal = 16.dp)) { head() }
    LazyColumn(
        state = list, verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp), modifier = Modifier.testTag("editor"),
    ) {
        if (low) item { head() }
        item { States(span.activity) { go(e.become(it)) } }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Nudge("Start", span.startMs, e.startMoves, "nothing recorded before it") { go(e.moveStart(span.startMs + it)) }
                Nudge("End", span.endMs, e.endMoves, "nothing recorded after it") { go(e.moveEnd(span.endMs + it)) }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Action("Split", e.canSplit) { go(e.split()) }
                Action("Join before", e.canJoinPrevious) { go(e.join(next = false)) }
                Action("Join after", e.canJoinNext) { go(e.join(next = true)) }
            }
        }
        item {
            val leg = remember(e) { e.day.legs.firstOrNull { it.startMs >= span.startMs && it.endMs <= span.endMs } }
            TrackMap(
                e.day, highlight = leg, marker = spot?.let { pointAt(e.day, it) }, title = "Where it was",
                focus = remember(span) { span.startMs - 60_000..span.endMs + 60_000 },
            )
        }
        item { TrimCard(e, go) }
        item { Text("All segments", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp)) }
        itemsIndexed(e.segments, key = { _, sp -> sp.startMs }) { i, sp ->
            SegmentRow(names[i], sp, e.day, units, i == e.picked) { pick(e.pick(i)) }
        }
    }
}

/** One line on a segment: when, how long, and what it adds up to. */
private fun about(s: SessionSummary, sp: Span, u: Units): String {
    val leg = s.legs.firstOrNull { it.startMs >= sp.startMs && it.endMs <= sp.endMs && it.type == Edits.type(sp.activity) }
    val more = when {
        leg == null -> ""
        leg.type == LegType.RUN -> " · ${u.alt(leg.verticalM)} · top ${u.speed(leg.maxSpeedMps)}"
        else -> " · ${u.alt(leg.verticalM)} up"
    }
    return Units.duration(sp.durationS) + more
}

@Composable
private fun Arrow(sign: String, label: String, on: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(52.dp).clip(CircleShape).background(if (on) Palette.panelHi else Palette.panel)
            .clickable(enabled = on, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { Text(sign, fontSize = 28.sp, color = if (on) Color.White else Palette.other) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun States(now: Activity, onPick: (Activity) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (a in Activity.entries) {
            val on = a == now
            val shape = RoundedCornerShape(22.dp)
            Row(
                Modifier.height(44.dp).clip(shape).background(if (on) activityColor(a) else Palette.panel)
                    .border(1.dp, if (on) activityColor(a) else Palette.other, shape)
                    .clickable { onPick(a) }.padding(horizontal = 14.dp).testTag("state ${a.name}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!on) Box(Modifier.size(10.dp).clip(CircleShape).background(activityColor(a)))
                Text((if (on) "" else "  ") + a.label, color = if (on) Palette.bg else Color.White, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, fontSize = 15.sp)
            }
        }
    }
}

/** An end's time, and buttons that move it a little. */
@Composable
private fun Nudge(name: String, tMs: Long, moves: Boolean, stuck: String, onMove: (Long) -> Unit) {
    Column {
        Row {
            Text(name, color = Palette.muted, fontSize = 14.sp, modifier = Modifier.width(48.dp))
            Text(clockS(tMs), fontWeight = FontWeight.SemiBold, fontSize = 14.sp, modifier = Modifier.testTag("$name time"))
            if (!moves) Text(" · $stuck", color = Palette.muted, fontSize = 14.sp)
        }
        if (moves) Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((label, by) in listOf("−1 min" to -60_000L, "−10 s" to -10_000L, "+10 s" to 10_000L, "+1 min" to 60_000L)) {
                Box(
                    Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp)).background(Palette.panelHi)
                        .clickable { onMove(by) }.testTag("$name $label"),
                    contentAlignment = Alignment.Center,
                ) { Text(label, fontSize = 14.sp, maxLines = 1) }
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.Action(label: String, on: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = on, contentPadding = PaddingValues(horizontal = 4.dp), modifier = Modifier.weight(1f).height(44.dp)) {
        Text(label, fontSize = 14.sp, maxLines = 1)
    }
}

@Composable
private fun SegmentRow(name: String, sp: Span, day: SessionSummary, units: Units, on: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(10.dp)).background(if (on) Palette.panelHi else Palette.panel)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(6.dp).height(34.dp).clip(RoundedCornerShape(3.dp)).background(activityColor(sp.activity)))
        Column(Modifier.padding(start = 12.dp).weight(1f)) {
            Text(name, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
            Text(about(day, sp, units), color = Palette.muted, fontSize = 13.sp, maxLines = 1)
        }
        Text(dayClock(sp.startMs), color = Palette.muted, fontSize = 13.sp, textAlign = TextAlign.End)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TrimCard(e: Editing, go: (Editing) -> Unit) {
    val t0 = e.raw.track.first().tMs
    val span = (e.raw.track.last().tMs - t0).coerceAtLeast(1).toFloat()
    var trim by remember(e.day.startMs, e.day.endMs) {
        mutableStateOf(((e.day.startMs - t0) / span).coerceIn(0f, 1f)..((e.day.endMs - t0) / span).coerceIn(0f, 1f))
    }
    fun at(f: Float) = t0 + (f * span.toDouble()).toLong()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("Keep the day from ${dayClock(at(trim.start))} to ${dayClock(at(trim.endInclusive))}", fontWeight = FontWeight.SemiBold)
            Text("Trim the walk from the car, or the drive home", color = Palette.muted, fontSize = 13.sp)
            RangeSlider(value = trim, onValueChange = { trim = it }, onValueChangeFinished = {
                val a = at(trim.start); val b = at(trim.endInclusive)
                if (a > e.day.startMs + 1000 || b < e.day.endMs - 1000) go(e.trim(a, b, System.currentTimeMillis()))
            })
        }
    }
}

// ---- drawing ------------------------------------------------------------------------------

/** The whole day as one coloured bar: tap or slide along it to pick. */
@Composable
private fun DayStrip(e: Editing, onPick: (Long) -> Unit) {
    val pick by rememberUpdatedState(onPick)
    val t0 = e.segments.first().startMs
    val len = (e.segments.last().endMs - t0).coerceAtLeast(1)
    val timeAt by rememberUpdatedState { x: Float, w: Int -> t0 + (x.coerceIn(0f, w.toFloat()) / w.coerceAtLeast(1) * len.toDouble()).toLong() }
    Canvas(
        Modifier.fillMaxWidth().height(36.dp).testTag("day strip").pointerInput(Unit) {
            awaitEachGesture {
                val d = awaitFirstDown()
                d.consume(); pick(timeAt(d.position.x, size.width))
                do {
                    val ev = awaitPointerEvent()
                    val c = ev.changes.first()
                    if (c.pressed && c.position != c.previousPosition) { c.consume(); pick(timeAt(c.position.x, size.width)) }
                } while (ev.changes.any { it.pressed })
            }
        },
    ) {
        fun x(t: Long) = ((t - t0).toDouble() / len * size.width).toFloat()
        val m = 6.dp.toPx()
        for (sp in e.segments) drawRect(activityColor(sp.activity), Offset(x(sp.startMs), m), Size((x(sp.endMs) - x(sp.startMs)).coerceAtLeast(1f), size.height - 2 * m))
        // The picked one, at least wide enough to see.
        val mid = (x(e.span.startMs) + x(e.span.endMs)) / 2
        val w = maxOf(x(e.span.endMs) - x(e.span.startMs) + 4.dp.toPx(), 10.dp.toPx())
        drawRoundRect(Palette.bg, Offset(mid - w / 2 - 1.dp.toPx(), 0f), Size(w + 2.dp.toPx(), size.height), CornerRadius(5.dp.toPx()), style = Stroke(5.dp.toPx()))
        drawRoundRect(Color.White, Offset(mid - w / 2, 1.dp.toPx()), Size(w, size.height - 2.dp.toPx()), CornerRadius(4.dp.toPx()), style = Stroke(2.dp.toPx()))
    }
}

private enum class Grip { START, END }

/**
 * Altitude and speed around the picked segment, coloured by state. Drag the two grips to move its
 * ends, tap another segment to pick that one.
 */
@Composable
private fun SegmentChart(e: Editing, onPick: (Long) -> Unit, onMoving: (Long) -> Unit, onStart: (Long) -> Unit, onEnd: (Long) -> Unit) {
    val haptic = LocalHapticFeedback.current
    val span = e.span
    val day = e.day
    val track = day.track
    // The view only moves once a change is made, never under the finger.
    val pad = maxOf(((span.endMs - span.startMs) * 0.5).toLong(), 45_000L)
    val from = maxOf(track.first().tMs, span.startMs - pad)
    val to = minOf(track.last().tMs, span.endMs + pad)
    val alt = remember(e) { Insights.window(track, from.toDouble(), to.toDouble(), 600, { it.tMs.toDouble() }, { it.altM }) }
    val spd = remember(e) { Insights.window(track, from.toDouble(), to.toDouble(), 600, { it.tMs.toDouble() }, { it.speedMps }) }
    val zone = LocalDayZone.current
    var held by remember(e) { mutableStateOf<Pair<Grip, Long>?>(null) }
    val a = held?.takeIf { it.first == Grip.START }?.second ?: span.startMs
    val b = held?.takeIf { it.first == Grip.END }?.second ?: span.endMs
    val spans = remember(e, a, b) { if (held == null) e.segments else e.preview(a, b) }

    val moving by rememberUpdatedState(onMoving)
    val pick by rememberUpdatedState(onPick)
    val start by rememberUpdatedState(onStart)
    val end by rememberUpdatedState(onEnd)

    Canvas(
        Modifier.fillMaxWidth().height(190.dp).clip(RoundedCornerShape(12.dp)).background(Palette.panel).systemGestureExclusion().clipToBounds()
            .testTag("segment chart").pointerInput(e) {
                val w = size.width.toFloat().coerceAtLeast(1f)
                fun x(t: Long) = ((t - from).toDouble() / (to - from).coerceAtLeast(1) * w).toFloat()
                fun t(x: Float) = from + (x / w * (to - from).toDouble()).toLong()
                val near = 32.dp.toPx()
                val gripX = 14.dp.toPx() // grips hang outside the segment
                val magnet = 8.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    val px = down.position.x
                    val ds = if (e.startMoves) minOf(abs(px - x(span.startMs)), abs(px - x(span.startMs) + gripX)) else Float.MAX_VALUE
                    val de = if (e.endMoves) minOf(abs(px - x(span.endMs)), abs(px - x(span.endMs) - gripX)) else Float.MAX_VALUE
                    val grip = when { minOf(ds, de) > near -> null; ds <= de -> Grip.START; else -> Grip.END }
                    val x0 = x(if (grip == Grip.START) span.startMs else span.endMs)
                    var moved = false
                    var snapped: Long? = null
                    while (true) {
                        val ev = awaitPointerEvent()
                        val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                        c.consume()
                        val dx = c.position.x - px
                        if (!moved && abs(dx) > viewConfiguration.touchSlop / 2) moved = true
                        if (grip != null && moved) {
                            val at = (x0 + dx).coerceIn(0f, w)
                            // Other segments' ends pull a little, so taking in a whole one is easy.
                            val edge = e.segments.asSequence().flatMap { sequenceOf(it.startMs, it.endMs) }
                                .filter { it in from..to }.minByOrNull { abs(x(it) - at) }?.takeIf { abs(x(it) - at) < magnet }
                            val want = edge ?: t(at)
                            val got = if (grip == Grip.START) e.startAt(want) else e.endAt(want)
                            if (edge != snapped) { if (edge != null) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); snapped = edge }
                            held = grip to got
                            moving(got)
                        }
                        if (!c.pressed) break
                    }
                    val h = held
                    when {
                        h != null -> { held = null; if (h.first == Grip.START) start(h.second) else end(h.second) }
                        !moved -> t(px).let { if (it < span.startMs || it >= span.endMs) pick(it) }
                    }
                }
            },
    ) {
        if (alt.size < 2) return@Canvas
        fun x(t: Long) = ((t - from).toDouble() / (to - from).coerceAtLeast(1) * size.width).toFloat()
        val top = 22.dp.toPx()
        val split = size.height * 0.62f
        val base = size.height - 20.dp.toPx()
        // The picked segment's ground.
        drawRect(activityColor(span.activity).copy(alpha = 0.16f), Offset(x(a), 0f), Size(x(b) - x(a), size.height))

        val lo = alt.minOf { it.altM }; val range = (alt.maxOf { it.altM } - lo).coerceAtLeast(15.0)
        val fast = spd.maxOf { it.speedMps }.coerceAtLeast(3.0)
        fun ya(v: Double) = (split - (v - lo) / range * (split - top)).toFloat()
        fun ys(v: Double) = (base - v / fast * (base - split - 8.dp.toPx())).toFloat()
        curve(alt, spans, ::x, { ya(it.altM) }, 3.dp.toPx())
        curve(spd, spans, ::x, { ys(it.speedMps) }, 1.5.dp.toPx())
        drawLine(Palette.other.copy(alpha = 0.5f), Offset(0f, base), Offset(size.width, base))
        small("Altitude", 6.dp.toPx(), split - 4.dp.toPx()); small("Speed", 6.dp.toPx(), base - 4.dp.toPx())

        // Ends: a line with a grip hanging outside, so short segments leave room for both.
        fun grip(px: Float, dir: Int, on: Boolean) {
            val c = if (on) Color.White else Palette.other
            drawLine(c, Offset(px, 0f), Offset(px, size.height), 2.dp.toPx())
            if (!on) return
            val g = Offset(px + dir * 14.dp.toPx(), split)
            drawCircle(Palette.bg, 15.dp.toPx(), g); drawCircle(Color.White, 13.dp.toPx(), g)
            for (k in -1..1) drawLine(Palette.bg, g + Offset(k * 4.dp.toPx(), -5.dp.toPx()), g + Offset(k * 4.dp.toPx(), 5.dp.toPx()), 1.5.dp.toPx())
        }
        grip(x(a), -1, e.startMoves); grip(x(b), 1, e.endMoves)
        held?.let { (g, t) -> small(SessionStore.clockS(t, zone), x(t).coerceIn(44.dp.toPx(), size.width - 44.dp.toPx()), 16.dp.toPx(), Color.White, 14f, center = true) }
        if (held == null) small(SessionStore.clock(from, zone), 6.dp.toPx(), 16.dp.toPx())
    }
}

/** A line through [pts], each stretch in its segment's colour. */
private fun DrawScope.curve(pts: List<TrackPoint>, spans: List<Span>, x: (Long) -> Float, y: (TrackPoint) -> Float, width: Float) {
    var k = 0
    var i = 1
    while (i < pts.size) {
        val mid = (pts[i - 1].tMs + pts[i].tMs) / 2
        while (k < spans.size && spans[k].endMs <= mid) k++
        val sp = spans.getOrNull(k)?.takeIf { it.startMs <= mid }
        val path = Path().apply { moveTo(x(pts[i - 1].tMs), y(pts[i - 1])) }
        do { path.lineTo(x(pts[i].tMs), y(pts[i])); i++ } while (i < pts.size && sp != null && (pts[i - 1].tMs + pts[i].tMs) / 2 < sp.endMs)
        // Nothing is known between two recordings.
        if (sp != null) drawPath(path, activityColor(sp.activity), style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

private fun DrawScope.small(text: String, x: Float, y: Float, color: Color = Palette.muted, sp: Float = 11f, center: Boolean = false) {
    drawContext.canvas.nativeCanvas.drawText(text, x, y, android.graphics.Paint().apply {
        isAntiAlias = true; this.color = color.toArgb(); textSize = sp.sp.toPx()
        textAlign = if (center) android.graphics.Paint.Align.CENTER else android.graphics.Paint.Align.LEFT
    })
}
