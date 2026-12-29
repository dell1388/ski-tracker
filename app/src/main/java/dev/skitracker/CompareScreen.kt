package dev.skitracker

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.skitracker.core.ChartPoint
import dev.skitracker.core.Compare
import dev.skitracker.core.DayRecord
import dev.skitracker.core.FriendDay
import dev.skitracker.core.Insights
import dev.skitracker.core.Leg
import dev.skitracker.core.LegType
import dev.skitracker.core.RunItem
import dev.skitracker.core.RunQuery
import dev.skitracker.core.SessionSummary
import dev.skitracker.core.SharedDay
import dev.skitracker.core.Timeline
import dev.skitracker.core.TimeBase
import dev.skitracker.core.TrackPoint
import dev.skitracker.core.TrailMatcher
import dev.skitracker.core.Zones
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/** The two days' colours, apart for every kind of colour vision and on the dark cards. */
private val ONE = Color(0xFF3BA7DC)
private val TWO = Color(0xFFE8762C)

/** A day to compare, your own or a friend's, as a name that survives the page being closed. */
internal object DayRef {
    fun own(id: String) = "own/$id"
    fun friend(id: String) = "friend/$id"

    /** Your own day from the same date as [f], which is what a friend's day is mostly compared with. */
    fun matching(ctx: Context, f: FriendDay): String? {
        val date = Zones.date(f.day.summary.startMs, f.day.zoneOrHere)
        val same = SessionStore.list(ctx).filter { id -> !SessionStore.isRecording(id) && id.toLongOrNull()?.let { Zones.date(it, SessionStore.zoneOrHere(ctx, id)) } == date }
        return (same.firstOrNull { !SessionStore.isDemo(ctx, it) } ?: same.firstOrNull())?.let(::own)
    }
}

/** One side of the comparison. */
private class Side(val ref: String, val name: String, val day: DayRecord, val runs: List<RunItem>) {
    val s: SessionSummary get() = day.summary
    val ownId: String? get() = ref.removePrefix("own/").takeIf { it != ref }
}

private fun loadSide(ctx: Context, ref: String): Side? {
    val id = ref.substringAfter('/')
    if (ref.startsWith("own/")) {
        if (!SessionStore.dir(ctx, id).exists()) return null
        val d = PisteRepo.day(ctx, id)
        return Side(ref, "You", d, RunQuery.fromDay(d))
    }
    val f = FriendStore.load(ctx, id) ?: return null
    return Side(ref, FriendStore.nameOf(f), f.day, RunQuery.fromDay(f.day))
}

private sealed interface Loaded {
    data object Busy : Loaded
    data class Failed(val which: Int) : Loaded
    class Ready(val a: Side, val b: Side) : Loaded
}

private fun loadBoth(ctx: Context, a: String, b: String): Loaded = try {
    val x = loadSide(ctx, a); var y = loadSide(ctx, b)
    if (x == null || !SharedDay.hasSkiing(x.s)) Loaded.Failed(0) else if (y == null || !SharedDay.hasSkiing(y.s)) Loaded.Failed(1) else {
        // Two of your own days go by their dates.
        var p: Side = x
        fun date(s: Side) = SessionStore.shortDay(s.s.startMs, s.day.zone)
        if (a.startsWith("own/") && b.startsWith("own/")) { p = Side(a, date(x), x.day, x.runs); y = Side(b, date(y), y.day, y.runs) }
        // Trails missing on one side can be told from the other's map.
        fun named(s: Side, other: Side): Side {
            if (s.day.trails?.any { it != null } == true) return s
            val map = other.ownId?.let { PisteRepo.cached(ctx, it) } ?: return s
            val d = s.day.copy(trails = TrailMatcher.match(s.s, map))
            return Side(s.ref, s.name, d, RunQuery.fromDay(d))
        }
        Loaded.Ready(named(p, y), named(y, p))
    }
} catch (e: OutOfMemoryError) { Loaded.Failed(1) }

/** Two days laid over each other: numbers side by side, one map, shared graphs, and any two runs. */
@Composable
internal fun CompareScreen(a: String?, b: String?, units: Units, onPick: (first: Boolean, ref: String) -> Unit, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var picking by rememberSaveable { mutableStateOf<Int?>(null) }
    val side = picking ?: if (a == null) 0 else if (b == null) 1 else null
    if (side != null) {
        val back: () -> Unit = { if (picking != null) picking = null else onBack() }
        BackHandler { back() }
        DayPicker(if (side == 0) b else a, units, onBack = back) { picking = null; onPick(side == 0, it) }
        return
    }
    BackHandler { onBack() }
    val both by produceState<Loaded>(Loaded.Busy, a, b) { value = Loaded.Busy; value = withContext(Dispatchers.IO) { loadBoth(ctx, a!!, b!!) } }
    when (val l = both) {
        Loaded.Busy -> Column { TextButton(onClick = onBack) { Text("← Back") }; Text("Loading…", color = Palette.muted) }
        is Loaded.Failed -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(onClick = onBack) { Text("← Back") }
            Text("That day can't be opened any more.")
            OutlinedButton(onClick = { picking = l.which }) { Text("Pick another day") }
        }
        is Loaded.Ready -> Comparison(l.a, l.b, units, onBack) { picking = it }
    }
}

@Composable
private fun DayPicker(other: String?, units: Units, onBack: () -> Unit, onPick: (String) -> Unit) {
    val ctx = LocalContext.current
    val friends by produceState<List<FriendDay>>(emptyList()) { value = withContext(Dispatchers.IO) { FriendStore.list(ctx) } }
    val own by produceState<List<DayRecord>>(emptyList()) {
        withContext(Dispatchers.IO) {
            for (id in SessionStore.list(ctx)) {
                ensureActive()
                if (SessionStore.isRecording(id)) continue
                val d = SessionStore.record(ctx, id)
                if (d.summary.legs.any { it.type != LegType.CLIMB }) value = value + d
            }
        }
    }
    LazyColumn(Modifier.testTag("day picker"), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("← Back") }
                Text("Compare with", fontWeight = FontWeight.SemiBold)
            }
        }
        val f = friends.filter { DayRef.friend(it.day.id) != other }
        if (f.isNotEmpty()) item { Text("Friends", fontWeight = FontWeight.SemiBold) }
        items(f, key = { "f" + it.day.id }) { x -> FriendCard(x, units) { onPick(DayRef.friend(x.day.id)) } }
        val o = own.filter { DayRef.own(it.id) != other }
        if (o.isNotEmpty()) item { Text("Your days", fontWeight = FontWeight.SemiBold) }
        items(o, key = { "o" + it.id }) { d -> DayCard(d, units, SessionStore.isDemo(ctx, d.id)) { onPick(DayRef.own(d.id)) } }
        if (f.isEmpty() && o.isEmpty()) item { Text("No other day yet. Record one, or open a friend's under Days.", color = Palette.muted) }
    }
}

// ---- the page -----------------------------------------------------------------------------

@Composable
private fun Comparison(a: Side, b: Side, units: Units, onBack: () -> Unit, onChange: (Int) -> Unit) {
    var base by rememberSaveable(a.ref, b.ref) { mutableStateOf(Compare.usual(a.s, b.s)) }
    val shift = remember(a, b, base) { Compare.shift(a.day, b.day, base) }
    val from = minOf(a.s.startMs, b.s.startMs + shift)
    val to = maxOf(a.s.endMs, b.s.endMs + shift).coerceAtLeast(from + 1)
    // Where the slider stands, as part of the time both days span; null until it's touched.
    var at by rememberSaveable(a.ref, b.ref) { mutableStateOf<Float?>(null) }
    val t = at?.let { from + (it.toDouble() * (to - from)).toLong() }
    val graphs = rememberChartZoom("${a.ref}|${b.ref}|$base")
    val near = remember(a, b) { Compare.samePlace(a.s.track, b.s.track) }
    /** A moment on the shared time line, in words. */
    val clock: (Long) -> String = { ms ->
        if (base == TimeBase.CLOCK) SessionStore.clock(ms, a.day.zone)
        else (ms - Compare.startOf(a.s)).let { d -> (if (d < 0) "−" else "+") + String.format("%d:%02d", abs(d) / 3_600_000, abs(d) / 60_000 % 60) }
    }

    LazyColumn(Modifier.testTag("comparison"), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("← Back") }
                Text("Compare", fontWeight = FontWeight.SemiBold)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SideCard(a, ONE, Modifier.weight(1f)) { onChange(0) }
                SideCard(b, TWO, Modifier.weight(1f)) { onChange(1) }
            }
        }
        item { Numbers(a, b, units) }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Line up by", color = Palette.muted, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (x in TimeBase.entries) FilterChip(selected = base == x, onClick = { base = x }, label = { Text(x.label) })
                }
            }
        }
        item {
            if (near) CompareMap("Map", a, b, null, t, t?.minus(shift))
            else ChartCard("Map") { Text("These days were on different mountains, so there's no map to share.", color = Palette.muted, fontSize = 14.sp) }
        }
        item { AtTheSameTime(a, b, units, at, t, t?.minus(shift), t?.let(clock)) { at = it } }
        item {
            val x = remember(a) { Compare.verticalSoFar(a.s) }
            val y = remember(b, shift) { Compare.verticalSoFar(b.s).map { ChartPoint(it.x + shift, it.y) } }
            ChartCard("Vertical so far", units.altUnit) {
                Overlay(x, y, graphs, from.toDouble(), to.toDouble(), "compare vertical", DAY_MIN / (to - from), yMin = 0.0, minSpan = 50.0, mark = t?.toDouble()) { units.altShort(it) }
                Axis(graphs, from, to, clock); Key(a, b)
            }
        }
        item {
            ChartCard("Altitude", units.altUnit) {
                DayOverlay(a, b, shift, graphs, from, to, "compare altitude", t, minSpan = 20.0, value = { it.altM }) { units.altShort(it) }
                Axis(graphs, from, to, clock); Key(a, b)
            }
        }
        item {
            ChartCard("Speed", units.speedUnit) {
                DayOverlay(a, b, shift, graphs, from, to, "compare speed", t, yMin = 0.0, minSpan = 2.0, value = { it.speedMps }) { units.speedShort(it) }
                Axis(graphs, from, to, clock); Key(a, b)
            }
        }
        item { SpeedSpreads(a, b, units) }
        item { RunAgainstRun(a, b, units) }
    }
}

@Composable
private fun SideCard(s: Side, color: Color, modifier: Modifier, onClick: () -> Unit) {
    Card(modifier.clickable(onClick = onClick)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Dot(color)
                Text("  ${s.name}", fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(SessionStore.shortDay(s.s.startMs, s.day.zone) + (s.day.area?.let { " · $it" } ?: ""), color = Palette.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Change", color = Palette.accent, fontSize = 13.sp)
        }
    }
}

@Composable
private fun Dot(c: Color) { Box(Modifier.size(10.dp).clip(CircleShape).background(c)) }

@Composable
private fun Key(a: Side, b: Side) {
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        for ((s, c) in listOf(a to ONE, b to TWO)) Row(verticalAlignment = Alignment.CenterVertically) {
            Dot(c); Text(" ${s.name}", color = Palette.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 140.dp))
        }
    }
}

/** [better]: 1 = a's is the bigger number, -1 = b's, 0 = the same or nothing to rank. */
private class Line(val label: String, val a: String, val b: String, val better: Int)

@Composable
private fun Numbers(a: Side, b: Side, units: Units) {
    val lines = remember(a, b, units.imperial) {
        val x = a.s; val y = b.s
        // Ranked by what's shown, so two numbers that read the same count as the same.
        fun l(label: String, p: Double, q: Double, text: (Double) -> String) = text(p).let { s -> text(q).let { r -> Line(label, s, r, if (s == r) 0 else p.compareTo(q)) } }
        fun turns(s: SessionSummary) = s.runs.sumOf { r -> s.turns.count { (it.startMs + it.endMs) / 2 in r.startMs..r.endMs } }
        fun moved(s: SessionSummary) = s.turns.isNotEmpty() || s.hasMotion
        val n: (Double) -> String = { "${it.roundToInt()}" }
        listOf(
            l("Runs", x.runCount.toDouble(), y.runCount.toDouble(), n),
            l("Vertical", x.totalVerticalM, y.totalVerticalM, units::alt),
            l("Top speed", x.topSpeedMps, y.topSpeedMps, units::speed),
            l("Avg speed", x.avgRunSpeedMps, y.avgRunSpeedMps, units::speed),
            l("Distance", x.runDistanceM, y.runDistanceM, units::dist),
            l("Time skiing", x.runTimeS, y.runTimeS, Units::duration),
            l("Lifts", x.liftCount.toDouble(), y.liftCount.toDouble(), n),
            Line("Time in line", Units.duration(x.liftWaitS), Units.duration(y.liftWaitS), 0),
            Line("First lift", x.firstLiftMs?.let { SessionStore.clock(it, a.day.zone) } ?: "–", y.firstLiftMs?.let { SessionStore.clock(it, b.day.zone) } ?: "–", 0),
            l("Jumps", x.jumpCount.toDouble(), y.jumpCount.toDouble(), n),
            l("Best air", x.longestAirS, y.longestAirS) { if (it > 0) "%.2f s".format(it) else "–" },
        ) + if (!moved(x) && !moved(y)) emptyList() else listOf(
            turns(x).let { p -> turns(y).let { q -> Line("Turns", if (moved(x)) "$p" else "–", if (moved(y)) "$q" else "–", if (moved(x) && moved(y)) p.compareTo(q) else 0) } },
            Line("Wipeouts", if (moved(x)) "${x.wipeouts.size}" else "–", if (moved(y)) "${y.wipeouts.size}" else "–", 0),
        )
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp).testTag("numbers"), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1.1f))
                for ((s, c) in listOf(a to ONE, b to TWO)) Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    Dot(c); Text(" ${s.name}", fontSize = 13.sp, color = Palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            for (l in lines) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(l.label, Modifier.weight(1.1f), color = Palette.muted, fontSize = 14.sp)
                Text(l.a, Modifier.weight(1f), textAlign = TextAlign.End, fontSize = 15.sp, fontWeight = if (l.better > 0) FontWeight.Bold else FontWeight.Normal, color = if (l.better > 0) Color.White else Color.Unspecified)
                Text(l.b, Modifier.weight(1f), textAlign = TextAlign.End, fontSize = 15.sp, fontWeight = if (l.better < 0) FontWeight.Bold else FontWeight.Normal, color = if (l.better < 0) Color.White else Color.Unspecified)
            }
        }
    }
}

/** A slider through both days at once: where each was, on the map and in words. */
@Composable
private fun AtTheSameTime(a: Side, b: Side, units: Units, at: Float?, ta: Long?, tb: Long?, clock: String?, onMove: (Float) -> Unit) {
    val x = remember(a) { Timeline.of(a.s) }
    val y = remember(b) { Timeline.of(b.s) }
    @Composable fun line(s: Side, c: Color, spans: List<dev.skitracker.core.Span>, t: Long?) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Dot(c)
            val p = t?.takeIf { it in s.s.startMs..s.s.endMs }?.let { pointAt(s.s, it) }
            Text(
                if (t == null) "  ${s.name}" else if (p == null) "  Not skiing ${if (t < s.s.startMs) "yet" else "any more"}"
                else "  ${doing(s.s, spans, s.day.trails, t)} · ${units.speed(p.speedMps)} · ${units.alt(p.altM)}",
                fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(clock ?: "Drag to see where each was", fontWeight = if (clock != null) FontWeight.SemiBold else FontWeight.Normal, color = if (clock != null) Color.Unspecified else Palette.muted, fontSize = 14.sp)
            line(a, ONE, x, ta); line(b, TWO, y, tb)
            Slider(value = at ?: 0f, onValueChange = onMove, modifier = Modifier.testTag("compare slider"))
        }
    }
}

// ---- graphs -------------------------------------------------------------------------------

private const val DAY_MIN = 20_000.0

@Composable
private fun Axis(zoom: ChartZoom, from: Long, to: Long, clock: (Long) -> String) {
    val (x, y) = zoom.window.range(from.toDouble(), to.toDouble())
    ZoomAxis(zoom, clock(x.toLong()), clock(y.toLong()))
}

/** Something about every track point of both days, over the shared time. */
@Composable
private fun DayOverlay(
    a: Side, b: Side, shift: Long, zoom: ChartZoom, from: Long, to: Long, tag: String, mark: Long?,
    yMin: Double? = null, minSpan: Double, value: (TrackPoint) -> Double, yLabel: (Double) -> String,
) {
    val x = remember(a) { a.s.track.map { ChartPoint(it.tMs.toDouble(), value(it)) } }
    val y = remember(b, shift) { b.s.track.map { ChartPoint((it.tMs + shift).toDouble(), value(it)) } }
    Overlay(x, y, zoom, from.toDouble(), to.toDouble(), tag, DAY_MIN / (to - from), yMin, minSpan, mark?.toDouble(), yLabel)
}

/** Two lines on one pair of axes. The height fits what's on screen of both. [mark] is an upright line. */
@Composable
private fun Overlay(
    a: List<ChartPoint>, b: List<ChartPoint>, zoom: ChartZoom, from: Double, to: Double, tag: String, minWidth: Double,
    yMin: Double? = null, minSpan: Double, mark: Double? = null, yLabel: (Double) -> String,
) {
    val w = zoom.window
    val (lo, hi) = w.range(from, to)
    val seen = remember(a, b, w, from, to) { listOf(a, b).map { l -> Insights.window(l, lo, hi, 700, { it.x }, { it.y }) } }
    val all = seen.flatten().filter { it.x in lo..hi }.ifEmpty { seen.flatten() }
    if (all.isEmpty()) return
    val bottom = yMin ?: all.minOf { it.y }
    val top = maxOf(all.maxOf { it.y }, bottom + minSpan)
    Canvas(Modifier.fillMaxWidth().height(150.dp).testTag(tag).chartGestures(zoom, 36.dp, minWidth.coerceAtMost(1.0))) {
        val left = 36.dp.toPx(); val pad = 2.dp.toPx()
        fun x(v: Double) = left + ((v - lo) / (hi - lo).coerceAtLeast(1e-9) * (size.width - left)).toFloat()
        fun y(v: Double) = pad + ((size.height - 2 * pad) * (1 - (v - bottom) / (top - bottom))).toFloat()
        gridLines(left, bottom, top, ::y, yLabel)
        clipRect(left = left) {
            // The second one first, so the first (you) is on top.
            for ((l, c) in listOf(seen[1] to TWO, seen[0] to ONE)) {
                if (l.size < 2) continue
                drawPath(Path().apply {
                    moveTo(x(l[0].x), y(l[0].y))
                    for (i in 1 until l.size) lineTo(x(l[i].x), y(l[i].y))
                }, c, style = Stroke(1.75.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            if (mark != null && mark in lo..hi) drawLine(Color.White.copy(alpha = 0.7f), Offset(x(mark), 0f), Offset(x(mark), size.height), 1.dp.toPx())
        }
    }
}

/** Both days' time at each speed (see [SpeedSpread]). */
@Composable
private fun SpeedSpreads(a: Side, b: Side, units: Units) {
    val curves = remember(a, b, units.imperial) {
        val one = units.speedValue(1.0)
        listOf(a, b).map { s -> Insights.speedSpread(s.s).map { ChartPoint(units.speedValue(it.x), it.y / one) } }
    }
    if (curves.any { it.isEmpty() }) return
    val highest = curves.maxOf { c -> c.maxOf { it.y } }
    val per = if (highest >= 60) 60.0 else 1.0
    val top = roundUp(highest / per)
    val fastest = curves.maxOf { it.last().x }
    ChartCard("Time at speed", "${if (per > 1) "minutes" else "seconds"} at each ${units.speedUnit}") {
        Canvas(Modifier.fillMaxWidth().height(160.dp).testTag("compare time at speed")) {
            val left = 28.dp.toPx(); val right = size.width - 8.dp.toPx(); val above = 6.dp.toPx(); val base = size.height - 18.dp.toPx()
            fun x(v: Double) = left + (v / fastest * (right - left)).toFloat()
            fun y(v: Double) = base - (v / top * (base - above)).toFloat()
            for (v in listOf(0.0, top / 2, top)) {
                drawLine(Palette.other.copy(alpha = 0.3f), Offset(left, y(v)), Offset(right, y(v)))
                label(plain(v), 0f, y(v) + 3.5.dp.toPx(), center = false, sizeSp = 10f)
            }
            for (v in 0..fastest.toInt() step if (fastest > 60) 10 else 5) label("$v", x(v.toDouble()), size.height - 3.dp.toPx())
            for ((c, color) in listOf(curves[1] to TWO, curves[0] to ONE)) drawPath(Path().apply {
                c.forEachIndexed { i, p -> if (i == 0) moveTo(x(p.x), y(p.y / per)) else lineTo(x(p.x), y(p.y / per)) }
            }, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        Key(a, b)
    }
}

// ---- one run against another --------------------------------------------------------------

@Composable
private fun RunAgainstRun(a: Side, b: Side, units: Units) {
    val first = remember(a, b) { Compare.bestPair(a.runs, b.runs) } ?: return
    var no by rememberSaveable(a.ref, b.ref) { mutableStateOf(first.first) }
    var other by rememberSaveable(a.ref, b.ref) { mutableStateOf(first.second) }
    val x = a.runs.firstOrNull { it.no == no } ?: a.runs.first()
    val y = b.runs.firstOrNull { it.no == other } ?: b.runs.first()
    val p = remember(a, x) { Insights.runProfile(a.s, x.leg) }
    val q = remember(b, y) { Insights.runProfile(b.s, y.leg) }
    val length = maxOf(p.first.lastOrNull()?.x ?: 0.0, q.first.lastOrNull()?.x ?: 0.0)
    val zoom = rememberChartZoom("${a.ref}/$no|${b.ref}/$other")
    val near = remember(a, b, x, y) { Compare.samePlace(Insights.legTrack(a.s, x.leg), Insights.legTrack(b.s, y.leg)) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Run against run", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                RunPick(a, x, ONE, units, "pick run 1") { no = it }
                RunPick(b, y, TWO, units, "pick run 2") { other = it }
                fun row(l: String, v: (Leg) -> String) = Triple(l, v(x.leg), v(y.leg))
                for ((l, v, u) in listOf(
                    row("Time") { Units.duration(it.durationS) }, row("Avg speed") { units.speed(it.avgSpeedMps) }, row("Top speed") { units.speed(it.maxSpeedMps) },
                    row("Vertical") { units.alt(it.verticalM) }, row("Distance") { units.dist(it.distanceM) },
                    Triple("Turns", if (x.turns > 0) "${x.turns}" else "–", if (y.turns > 0) "${y.turns}" else "–"),
                )) Row {
                    Text(l, Modifier.weight(1.1f), color = Palette.muted, fontSize = 14.sp)
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) { Dot(ONE); Text(" $v", fontSize = 15.sp) }
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) { Dot(TWO); Text(" $u", fontSize = 15.sp) }
                }
            }
        }
        if (length > 0) {
            ChartCard("Speed down the run", units.speedUnit) {
                Overlay(p.second, q.second, zoom, 0.0, length, "compare run speed", 50.0 / length, yMin = 0.0, minSpan = 2.0) { units.speedShort(it) }
                DistanceAxis(length, zoom, units); Key(a, b)
            }
            ChartCard("Profile", units.altUnit) {
                Overlay(p.first, q.first, zoom, 0.0, length, "compare profile", 50.0 / length, minSpan = 10.0) { units.altNumber(it) }
                DistanceAxis(length, zoom, units); Key(a, b)
            }
        }
        if (near) CompareMap("Where the two runs went", a, b, x.leg to y.leg, null, null)
    }
}

@Composable
private fun RunPick(s: Side, run: RunItem, c: Color, units: Units, tag: String, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    fun name(r: RunItem) = "Run ${r.no}" + (r.trailLabel?.let { " · $it" } ?: "")
    Box {
        Row(Modifier.fillMaxWidth().clip(CircleShape).background(Palette.panelHi).clickable { open = true }.padding(horizontal = 14.dp, vertical = 9.dp).testTag(tag), verticalAlignment = Alignment.CenterVertically) {
            Dot(c)
            Text("  ${name(run)}", Modifier.weight(1f), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Change", color = Palette.accent, fontSize = 13.sp)
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            for (r in s.runs) DropdownMenuItem(text = {
                Column {
                    Text(name(r), fontSize = 14.sp)
                    Text("${SessionStore.clock(r.leg.startMs, s.day.zone)} · ${units.alt(r.leg.verticalM)} · avg ${units.speed(r.leg.avgSpeedMps)}", color = Palette.muted, fontSize = 12.sp)
                }
            }, onClick = { open = false; onPick(r.no) })
        }
    }
}

// ---- the map ------------------------------------------------------------------------------

private class Lines(val runs: Map<Leg, MapLine>, val lifts: List<MapLine>)

private fun mapLine(p: List<TrackPoint>) = MapLine(DoubleArray(p.size) { Mercator.x(p[it].lon, 0.0) }, DoubleArray(p.size) { Mercator.y(p[it].lat, 0.0) })

private fun linesOf(ctx: Context, s: Side) = Lines(
    downhillLines(ctx, s.ownId, s.s),
    s.s.lifts.map { Insights.legTrack(s.s, it, 60) }.filter { it.size >= 2 }.map(::mapLine),
)

/**
 * Both days' runs on one map, the second's wide with the first's thin on top, so where both skied
 * the same line both colours show. [only]: just one run of each. [ta], [tb]: a dot for each at that time.
 */
@Composable
private fun CompareMap(title: String, a: Side, b: Side, only: Pair<Leg, Leg>?, ta: Long?, tb: Long?) {
    val ctx = LocalContext.current
    val tilesOn = remember { Settings.mapTiles(ctx) }
    val tileVersion by Tiles.version.collectAsState()
    val lines by produceState<Pair<Lines, Lines>?>(null, a, b) { value = withContext(Dispatchers.Default) { linesOf(ctx, a) to linesOf(ctx, b) } }
    // What to fit: all of both days' runs and lifts, or the two runs.
    val box = remember(a, b, only) {
        val pts = if (only != null) Insights.legPoints(a.s, only.first) + Insights.legPoints(b.s, only.second)
        else listOf(a, b).flatMap { s -> s.s.legs.filter { it.type != LegType.CLIMB }.flatMap { Insights.legTrack(s.s, it, 60) { p -> p.lat } + Insights.legTrack(s.s, it, 60) { p -> p.lon } } }
        doubleArrayOf(pts.minOf { it.lat }, pts.maxOf { it.lat }, pts.minOf { it.lon }, pts.maxOf { it.lon })
    }
    var zoomBy by remember(a, b, only) { mutableStateOf(0.0) }
    var center by remember(a, b, only) { mutableStateOf<Pair<Double, Double>?>(null) }
    val middle = (box[0] + box[1]) / 2 to (box[2] + box[3]) / 2
    val fit = remember { DoubleArray(1) }
    ChartCard(title) {
        Canvas(
            Modifier.fillMaxWidth().aspectRatio(if (only == null) 1.1f else 1.4f).clipToBounds().testTag("compare map").mapGestures(
                listOf(a, b, only),
                onTransform = { zoom, pan ->
                    val eff = fit[0] + zoomBy
                    val c = center ?: middle
                    center = Mercator.lat(Mercator.y(c.first, eff) - pan.y, eff) to Mercator.lon(Mercator.x(c.second, eff) - pan.x, eff)
                    if (zoom > 0f) zoomBy = (zoomBy + log2(zoom.toDouble())).coerceIn(-3.0, 6.0)
                },
                onReset = { zoomBy = 0.0; center = null },
            ),
        ) {
            tileVersion // redraw when tiles arrive
            val w = size.width.toDouble(); val h = size.height.toDouble()
            fit[0] = fitZoom(box[0], box[1], box[2], box[3], w, h, 18.dp.toPx().toDouble())
            val eff = fit[0] + zoomBy
            val c = center ?: middle
            val cx = Mercator.x(c.second, eff); val cy = Mercator.y(c.first, eff)
            // Quiet, and without the steepness colours, which would hide the second one's.
            if (tilesOn) drawTiles(ctx, c, eff, slope = false, gray = true)
            fun draw(l: MapLine, color: Color, width: Float) = line(l, eff, cx, cy, color, width)
            lines?.let { (p, q) ->
                if (only == null) for (l in p.lifts + q.lifts) draw(l, Palette.muted.copy(alpha = 0.5f), 1.dp.toPx())
                fun runs(x: Lines, leg: Leg?) = if (leg == null) x.runs.values else listOfNotNull(x.runs[leg])
                for (l in runs(q, only?.second)) draw(l, Palette.bg, 7.dp.toPx())
                for (l in runs(p, only?.first)) draw(l, Palette.bg, 4.5.dp.toPx())
                for (l in runs(q, only?.second)) draw(l, TWO, 5.dp.toPx())
                for (l in runs(p, only?.first)) draw(l, ONE, 2.5.dp.toPx())
            }
            for ((s, t, color) in listOf(Triple(b, tb, TWO), Triple(a, ta, ONE))) {
                val at = t?.takeIf { it in s.s.startMs..s.s.endMs }?.let { pointAt(s.s, it) } ?: continue
                val o = Offset((w / 2 + Mercator.x(at.lon, eff) - cx).toFloat(), (h / 2 + Mercator.y(at.lat, eff) - cy).toFloat())
                drawCircle(Color.White, 8.5.dp.toPx(), o); drawCircle(Palette.bg, 7.dp.toPx(), o); drawCircle(color, 5.5.dp.toPx(), o)
            }
            if (tilesOn) label(Tiles.ATTRIBUTION, 4.dp.toPx(), size.height - 4.dp.toPx(), center = false, sizeSp = 8f)
        }
        Key(a, b)
    }
}

private fun DrawScope.line(l: MapLine, eff: Double, cx: Double, cy: Double, color: Color, width: Float) {
    if (l.x.size < 2) return
    val k = 2.0.pow(eff)
    val p = Path()
    var px = Float.NaN; var py = Float.NaN
    for (i in l.x.indices) {
        val x = (size.width / 2 + l.x[i] * k - cx).toFloat(); val y = (size.height / 2 + l.y[i] * k - cy).toFloat()
        if (i == 0) p.moveTo(x, y)
        // Points closer than a pixel add nothing but drawing time.
        else if (i == l.x.size - 1 || abs(x - px) + abs(y - py) >= 1.5f) p.lineTo(x, y)
        else continue
        px = x; py = y
    }
    drawPath(p, color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
}
